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

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.function.BiFunction;

import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.AbstractBetween;
import com.landawn.abacus.query.condition.AbstractCondition;
import com.landawn.abacus.query.condition.AbstractIn;
import com.landawn.abacus.query.condition.AbstractInSubQuery;
import com.landawn.abacus.query.condition.All;
import com.landawn.abacus.query.condition.Any;
import com.landawn.abacus.query.condition.Between;
import com.landawn.abacus.query.condition.Binary;
import com.landawn.abacus.query.condition.Cell;
import com.landawn.abacus.query.condition.Clause;
import com.landawn.abacus.query.condition.ComposableCell;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.GroupBy;
import com.landawn.abacus.query.condition.Having;
import com.landawn.abacus.query.condition.In;
import com.landawn.abacus.query.condition.Join;
import com.landawn.abacus.query.condition.Junction;
import com.landawn.abacus.query.condition.Not;
import com.landawn.abacus.query.condition.NotBetween;
import com.landawn.abacus.query.condition.NotIn;
import com.landawn.abacus.query.condition.On;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.OrderBy;
import com.landawn.abacus.query.condition.Some;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.condition.Using;
import com.landawn.abacus.query.condition.Where;

/**
 * Adapts literal SQL before the query builder tokenizes it. A line break removed by the
 * builder can otherwise extend a comment over a comparison or the rest of a statement.
 * Only paths to changed literals are copied. Rendering the entire tree to text would
 * lose the values, types and ordering of bound parameters. Logical predicates can share
 * operands. One traversal takes one snapshot of each such operand, even for a custom
 * expression or junction whose accessor computes a new value on each call. Other
 * application conditions are left to the builder unless a parent around them must be
 * rebuilt, in which case they are captured once as the builder would capture them.
 */
abstract class DaoConditions {
    private static final Package CONDITION_PACKAGE = Condition.class.getPackage();
    private final boolean named;

    DaoConditions(final boolean named) {
        this.named = named;
    }

    /**
     * Rewrites dialect-specific literals in a SQL fragment so the builder reads them as the database does.
     *
     * @param sql the fragment: a column, table or join entity name, or a predicate expression
     * @param column {@code true} for a name or projection, {@code false} for a predicate expression
     * @return the original string instance when its spelling is already suitable for the builder, otherwise the rewrite
     */
    abstract String normalize(String sql, boolean column);

    private String column(final String name) {
        return normalize(name, true);
    }

    /**
     * Normalizes a table or join entity name; by default the same as a column name.
     *
     * @param name the table or join entity, possibly with an alias
     * @return the original string instance if unchanged, otherwise the rewrite
     */
    String table(final String name) {
        return column(name);
    }

    /**
     * Normalizes the text of a raw subquery of a named statement; by default the same as a predicate expression.
     *
     * @param sql the subquery, which the builder embeds verbatim
     * @return the original string instance if unchanged, otherwise the rewrite
     */
    String rawQuery(final String sql) {
        return normalize(sql, false);
    }

    // Application subclasses may compute an operand on demand. Reading it an extra
    // time before binding can select a different row.
    static boolean isBuiltIn(final Condition cond) {
        return cond.getClass().getPackage() == CONDITION_PACKAGE;
    }

    /**
     * Adapts a condition tree, normalizing every literal it renders, including a single outer literal.
     *
     * @param cond the condition; may be {@code null}
     * @return {@code cond} itself when nothing needs to change, {@code null} for {@code null}, otherwise a rebuilt tree
     *         that reuses unchanged built-in subtrees where possible; rebuilding a parent may materialize an unchanged
     *         application-defined operand once as a snapshot so its getters are not evaluated again during binding
     * @throws IllegalArgumentException if the tree is cyclic, or an application condition reports a structure the
     *         builder would reject (for example a clause inside a logical condition, or a SQL expression without a literal)
     */
    final Condition adapt(final Condition cond) {
        return adapt(cond, false);
    }

    /**
     * Adapts a condition tree as {@link #adapt(Condition)} does, optionally leaving a single outer literal unchanged.
     * Such a literal may become an ORDER BY or disappear when the DAO handles limits, so the caller's own scan
     * normalizes it; operands, joins and HAVING are still adapted.
     *
     * @param cond the condition; may be {@code null}
     * @param keepOuterLiteral whether to leave the outer literal (the condition itself, the operand of a WHERE, including
     *        the WHERE of a criteria, or the end of an unbranched chain of single-operand junctions) to the caller
     * @return {@code cond} itself when nothing needs to change, otherwise a rebuilt tree
     * @throws IllegalArgumentException as for {@link #adapt(Condition)}
     */
    final Condition adapt(final Condition cond, final boolean keepOuterLiteral) {
        if (cond == null) {
            return null;
        }

        // The builder visits these predicates for validation and again for rendering.
        // Snapshot overridden getters so those visits and the DAO's own scan agree.
        final boolean builtIn = isBuiltIn(cond);
        if (cond instanceof final SqlExpression literal) {
            if (!builtIn) {
                checkExpressionOperator(literal.operator());
            }
            final String sql = literal.literal();
            if (sql == null) {
                throw new IllegalArgumentException("SQL expression must have a literal");
            }
            final String next = keepOuterLiteral ? sql : normalize(sql, false);
            return builtIn && next == sql ? literal : Filters.expr(next);
        } else if (cond instanceof final Where where) {
            final DaoConditions nested = builtIn ? this : enterCustom(where);
            if (where.operator() != Operator.WHERE) {
                throw new IllegalArgumentException("Where must have the WHERE operator");
            }
            final Condition original = predicate(where.condition());
            final Condition next = nested.adapt(original, keepOuterLiteral);
            nested.leaveCustom(where);
            if (builtIn && next == original) {
                return where;
            }
            return Filters.where(next == original ? new Snapshots().of(next, Operator.WHERE) : next);
        } else if (builtIn && cond instanceof final Junction junction && junction.conditions().size() <= 2) {
            return smallJunction(junction, keepOuterLiteral);
        } else if (isLogical(cond)) {
            return logical(cond, keepOuterLiteral);
        } else if (!builtIn) {
            // Other application-defined conditions can compute their own binding values.
            return cond;
        }

        if (cond instanceof final Binary binary) {
            final String name = column(binary.propName());
            final Object value = binary.propValue();
            final Object next = isMembership(binary) && value instanceof final List<?> list ? values(list, false) : operand(value);
            if (name == binary.propName() && next == value) {
                return binary;
            }
            // The constructor and then the builder read a quantified value again. Capture an application one once.
            return new Binary(name, binary.operator(), next == value ? capturedQuantifier(value) : next);
        } else if (cond instanceof final AbstractBetween range) {
            return between(range);
        } else if (cond instanceof final AbstractIn in) {
            return membership(in);
        } else if (cond instanceof final AbstractInSubQuery in) {
            final List<String> columns = mapChanges(in.propNames(), DaoConditions::column);
            final SubQuery query = (SubQuery) adapt(in.subQuery());
            if (columns == null && query == in.subQuery()) {
                return cond;
            }
            final List<String> names = columns == null ? in.propNames() : columns;
            return in.operator() == Operator.IN ? Filters.in(names, query) : Filters.notIn(names, query);
        } else if (cond instanceof final SubQuery query) {
            return subQuery(query);
        } else if (cond instanceof final ComposableCell cell) {
            return adaptCell(cell, cell.condition());
        } else if (cond instanceof final Cell cell) {
            return clause(cell);
        } else if (cond instanceof final Criteria criteria) {
            return criteria(criteria, keepOuterLiteral);
        } else if (cond instanceof final Join join) {
            return join(join);
        }
        return cond;
    }

    // Filters.expr captures the text with Operator.EMPTY. Reject structural operators
    // first so the snapshot cannot turn an invalid clause or connector into a predicate.
    private static void checkExpressionOperator(final Operator operator) {
        switch (operator) {
            case null -> throw new IllegalArgumentException("SQL expression must have an operator");
            case ON, USING, ANY, SOME, ALL, JOIN, LEFT_JOIN, RIGHT_JOIN, FULL_JOIN, CROSS_JOIN, INNER_JOIN, NATURAL_JOIN, WHERE, GROUP_BY, HAVING, ORDER_BY, LIMIT, OFFSET, FOR_UPDATE, UNION_ALL, UNION, INTERSECT, EXCEPT, MINUS -> throw new IllegalArgumentException(
                    "Unexpected SQL expression operator: " + operator);
            default -> {
                // Ordinary expression operators are allowed by the builder.
            }
        }
    }

    private static Condition predicate(final Condition child) {
        // The constructors already enforce this for fixed operands. An overridden getter
        // can introduce another WHERE, even the enclosing clause itself, after construction.
        if (child == null || child instanceof Clause || child instanceof Criteria || child instanceof Join || child instanceof SubQuery || child instanceof On
                || child instanceof Using || child instanceof All || child instanceof Any || child instanceof Some) {
            throw new IllegalArgumentException("Expected a predicate inside a logical condition or WHERE");
        }
        return child;
    }

    // EXISTS, IN and comparison operands start independent walks of their subqueries. A custom
    // WHERE or junction can point back into an outer walk. Track only active custom nodes across
    // those walks, so a later sibling can legitimately use the same predicate with a different role.
    private DaoConditions enterCustom(final Condition node) {
        final CustomTraversal traversal = this instanceof final CustomTraversal current ? current : new CustomTraversal(this);
        if (traversal.active.put(node, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("Cyclic condition tree");
        }
        return traversal;
    }

    private void leaveCustom(final Condition node) {
        if (this instanceof final CustomTraversal traversal) {
            traversal.active.remove(node);
        }
    }

    // This wrapper lives only on the traversal stack. A failed walk leaves no state on the
    // adapter and ordinary built-in predicates do not need a second identity map.
    private static final class CustomTraversal extends DaoConditions {
        private final DaoConditions delegate;
        private final IdentityHashMap<Condition, Boolean> active = new IdentityHashMap<>(4);

        CustomTraversal(final DaoConditions delegate) {
            super(delegate.named);
            this.delegate = delegate;
        }

        @Override
        String normalize(final String sql, final boolean column) {
            return delegate.normalize(sql, column);
        }

        @Override
        String table(final String name) {
            return delegate.table(name);
        }

        @Override
        String rawQuery(final String sql) {
            return delegate.rawQuery(sql);
        }
    }

    private static boolean isLogical(final Condition cond) {
        return cond instanceof Junction || cond.getClass() == Not.class;
    }

    private Condition smallJunction(final Junction junction, final boolean keepOuterLiteral) {
        // A flat pair can share an operand only with its immediate sibling. Check identity
        // directly to avoid a stack frame and identity map for common two-term filters.
        final List<Condition> children = junction.conditions();
        if (children.isEmpty()) {
            return junction;
        }
        final boolean single = children.size() == 1;
        final Condition first = predicate(children.get(0));
        final Condition second = single ? first : predicate(children.get(1));
        if (isLogical(first) || isLogical(second)) {
            return logical(junction, keepOuterLiteral);
        }
        final Condition left = adapt(first, single && keepOuterLiteral);
        final Condition right = second == first ? left : adapt(second);
        if (left == first && right == second) {
            return junction;
        }
        final Operator operator = junction.operator();
        final Snapshots snapshots = new Snapshots();
        final Condition settledLeft = left == first ? snapshots.of(left, operator) : left;
        if (single) {
            return new Junction(operator, settledLeft);
        }
        return new Junction(operator, settledLeft, right == second ? snapshots.of(right, operator) : right);
    }

    /**
     * Supplies a rebuilt parent with the operands the builder would render. A public condition
     * constructor checks its operands again, and that check reads the accessors of an operand this
     * class leaves to the builder, such as an application NOT whose {@code condition()} computes
     * a value on each call. Capturing such an operand once per walk keeps one read per statement
     * even when its parent must be rebuilt, and an operand shared by several rebuilt parents is
     * captured only once. Built-in AND, OR and NOT are walked here without recursion, so a capture
     * never replaces a predicate that has a fixed role.
     */
    private static final class Snapshots {
        private IdentityHashMap<Condition, Condition> taken;

        Condition of(final Condition operand, final Operator parentOperator) {
            SnapshotFrame parent = null;
            Condition current = operand;

            while (true) {
                Condition result = taken == null ? null : taken.get(current);
                if (result == null) {
                    if (!isBuiltIn(current)) {
                        result = AbstractCondition.snapshotPredicate(current, String.valueOf(parentOperator), null);
                    } else if (isLogical(current)) {
                        final List<Condition> operands = current instanceof final Junction junction ? junction.conditions()
                                : ((Not) current).condition() == null ? List.of() : List.of(((Not) current).condition());
                        if (!operands.isEmpty()) {
                            parent = new SnapshotFrame(current, operands, parent);
                            current = operands.get(0);
                            continue;
                        }
                        result = current;
                    } else {
                        // Other built-in predicates have a fixed role and were checked when constructed.
                        result = current;
                    }
                    remember(current, result);
                }

                while (parent != null) {
                    if (parent.advance(current, result)) {
                        current = parent.operands.get(parent.index);
                        break;
                    }
                    current = parent.node;
                    result = parent.finish();
                    remember(current, result);
                    parent = parent.parent;
                }
                if (parent == null) {
                    return result;
                }
            }
        }

        private void remember(final Condition original, final Condition snapshot) {
            if (!isBuiltIn(original) || isLogical(original)) {
                if (taken == null) {
                    taken = new IdentityHashMap<>(4);
                }
                taken.put(original, snapshot);
            }
        }
    }

    private static final class SnapshotFrame {
        final Condition node;
        final List<Condition> operands;
        final SnapshotFrame parent;
        int index;
        List<Condition> changed;

        SnapshotFrame(final Condition node, final List<Condition> operands, final SnapshotFrame parent) {
            this.node = node;
            this.operands = operands;
            this.parent = parent;
        }

        boolean advance(final Condition original, final Condition result) {
            if (result != original) {
                if (changed == null) {
                    changed = new ArrayList<>(operands);
                }
                changed.set(index, result);
            }
            return ++index < operands.size();
        }

        Condition finish() {
            if (changed == null) {
                return node;
            }
            return node instanceof Junction ? new Junction(node.operator(), changed) : Filters.not(changed.get(0));
        }
    }

    /**
     * Walks AND, OR and built-in NOT in postorder without consuming one Java stack frame
     * per nested predicate. A new walk is started for each clause, since the outer WHERE
     * may reserve its literal while HAVING needs the normalized text of that same object.
     */
    private Condition logical(final Condition root, final boolean keepOuterLiteral) {
        DaoConditions traversal = this;
        IdentityHashMap<Condition, Condition> seen = null;
        final Snapshots snapshots = new Snapshots();
        LogicalFrame parent = null;
        Condition current = root;
        boolean keep = keepOuterLiteral;

        while (true) {
            Condition result = seen == null ? null : seen.get(current);
            // The root cannot be a completed child of itself. Use it as the in-progress
            // marker so an overridden conditions() cannot lead us around a cycle.
            if (parent != null && (current == root || result == root)) {
                throw new IllegalArgumentException("Cyclic condition tree");
            }
            if (result == null) {
                if (isLogical(current)) {
                    if (!isBuiltIn(current)) {
                        traversal = traversal.enterCustom(current);
                    }
                    final LogicalFrame frame = new LogicalFrame(current, parent);
                    if (frame.size > 0) {
                        if (parent != null) {
                            if (seen == null) {
                                seen = new IdentityHashMap<>(4);
                            }
                            seen.put(current, root);
                        }
                        // Only an unbranched chain of single-child junctions can be
                        // promoted to ORDER BY. No sibling can restore that role.
                        keep = keep && frame.children != null && frame.size == 1;
                        parent = frame;
                        current = parent.child();
                        continue;
                    }
                    result = frame.finish(null, snapshots);
                    traversal.leaveCustom(current);
                } else {
                    result = traversal.adapt(current, keep);
                }

                // An unchanged expression can still require a full SQL scan. Cache it
                // alongside rewritten nodes, without retaining every simple comparison.
                if (parent != null && (result != current || current instanceof SqlExpression) && (seen != null || parent.size > 1)) {
                    if (seen == null) {
                        seen = new IdentityHashMap<>(4);
                    }
                    seen.put(current, result);
                }
            }

            while (parent != null) {
                if (parent.advance(current, result)) {
                    current = parent.child();
                    break;
                }
                current = parent.node;
                result = parent.finish(result, snapshots);
                traversal.leaveCustom(current);
                parent = parent.parent;
                if (parent != null) {
                    seen.put(current, result); // replace the in-progress marker
                }
            }
            if (parent == null) {
                return result;
            }
        }
    }

    private static final class LogicalFrame {
        final Condition node;
        final LogicalFrame parent;
        final Operator operator;
        final List<Condition> children;
        final int size;
        final boolean custom;
        int index;
        List<Condition> changed;

        LogicalFrame(final Condition node, final LogicalFrame parent) {
            this.node = node;
            this.parent = parent;
            operator = node.operator();
            if (node instanceof final Junction junction) {
                final List<Condition> operands = junction.conditions();
                if (operands == null) {
                    throw new IllegalArgumentException("Junction conditions must not be null");
                }
                custom = !isBuiltIn(node);
                // A custom junction can expose a live view. Snapshot it before a child getter
                // can replace a sibling. The array also keeps indexed traversal linear for linked lists.
                children = custom ? new ArrayList<>(operands) : operands;
                size = children.size();
            } else {
                children = null;
                size = 1;
                custom = false;
            }
        }

        Condition child() {
            return predicate(children == null ? ((Not) node).condition() : children.get(index));
        }

        boolean advance(final Condition original, final Condition result) {
            if (children != null && result != original) {
                if (changed == null) {
                    changed = new ArrayList<>(children);
                }
                changed.set(index, result);
            }
            return ++index < size;
        }

        Condition finish(final Condition last, final Snapshots snapshots) {
            if (children == null) {
                return last == ((Not) node).condition() ? node : Filters.not(last);
            }
            if (changed == null) {
                if (!custom) {
                    return node;
                }
                // A custom junction is replaced by its snapshot even when no operand changed.
                changed = new ArrayList<>(children);
            }
            // The constructor and then the builder read every operand again. Capture an unchanged
            // application operand, such as a custom NOT, so both see the same value.
            for (int i = 0; i < size; i++) {
                final Condition operand = changed.get(i);
                if (operand == children.get(i)) {
                    changed.set(i, snapshots.of(operand, operator));
                }
            }
            return new Junction(operator, changed);
        }
    }

    private Condition adaptClause(final Condition clause) {
        return adapt(clause, clause instanceof Where);
    }

    private Criteria criteria(final Criteria criteria, final boolean keepOuterLiteral) {
        final List<Condition> clauses = mapChanges(criteria.conditions(), keepOuterLiteral ? DaoConditions::adaptClause : DaoConditions::adapt);
        if (clauses == null) {
            return criteria;
        }
        final List<Condition> original = criteria.conditions();
        final Snapshots snapshots = new Snapshots();
        for (int i = 0; i < clauses.size(); i++) {
            if (clauses.get(i) == original.get(i) && clauses.get(i) instanceof final Clause unchanged) {
                clauses.set(i, capturedClause(unchanged, snapshots));
            }
        }
        final Criteria.Builder builder = Criteria.builder().selectModifier(criteria.selectModifier());
        clauses.forEach(builder::add);
        return builder.build();
    }

    private Condition between(final AbstractBetween range) {
        final String name = column(range.propName());
        final Object min = range.minValue();
        final Object max = range.maxValue();
        final Object lower = operand(min);
        final Object upper = operand(max);
        if (name == range.propName() && min == lower && max == upper) {
            return range;
        }
        return range.operator() == Operator.BETWEEN ? new Between(name, lower, upper) : new NotBetween(name, lower, upper);
    }

    static boolean isMembership(final Binary binary) {
        return binary.operator() == Operator.IN || binary.operator() == Operator.NOT_IN;
    }

    private Condition membership(final AbstractIn in) {
        final List<String> columns = mapChanges(in.propNames(), DaoConditions::column);
        final List<?> original = in.values();
        final List<?> next = values(original, in.usesRowValueConstructor());
        if (columns == null && next == original) {
            return in;
        }
        // Even a single-column tuple is a row constructor. Its parameters must be
        // flattened in row order instead of binding a list as one scalar value.
        final List<String> names = columns == null ? in.propNames() : columns;
        final boolean include = in.operator() == Operator.IN;
        if (in.usesRowValueConstructor()) {
            return include ? new In(names, next) : new NotIn(names, next);
        }
        return include ? new In(names.get(0), next) : new NotIn(names.get(0), next);
    }

    private Object operand(final Object value) {
        return value instanceof final Condition expression ? adapt(expression) : value;
    }

    private Object row(final Object row) {
        return values((List<?>) row, false);
    }

    private List<?> values(final List<?> original, final boolean rows) {
        final List<?> copy = mapChanges(original, rows ? DaoConditions::row : DaoConditions::operand);
        return copy == null ? original : copy;
    }

    @SuppressWarnings("deprecation")
    private SubQuery subQuery(final SubQuery query) {
        if (query.rawSql() != null) {
            // The positional builder embeds raw SQL verbatim. Only named preparation
            // parses that text again and can change comment boundaries or quoted values.
            // Builder-backed snapshots are declared outside the condition package, so
            // adapt() has already returned them with their own binding logic intact.
            if (!named) {
                return query;
            }
            final String sql = rawQuery(query.rawSql());
            if (sql == query.rawSql()) {
                return query;
            }
            // Only the legacy two-string constructor preserves the origin of a named raw subquery.
            return query.entityName().isEmpty() ? new SubQuery(sql, query.parameters()) : new SubQuery(query.entityName(), sql);
        }
        final Condition inner = adapt(query.condition());
        final List<String> columns = mapChanges(query.selectPropNames(), DaoConditions::column);
        final String table = query.entityClass() == null ? table(query.entityName()) : null;
        if (inner == query.condition() && columns == null && (query.entityClass() != null || table == query.entityName())) {
            return query;
        }
        final List<String> names = columns == null ? query.selectPropNames() : columns;
        return query.entityClass() == null ? new SubQuery(table, names, inner) : new SubQuery(query.entityClass(), names, inner);
    }

    private Condition clause(final Cell cell) {
        // LIMIT has its own grammar and is checked separately by the DAO.
        if (cell.operator() == Operator.LIMIT) {
            return cell;
        }
        if (cell instanceof final Using using) {
            // USING renders column names directly. A line comment can swallow its closing
            // parenthesis when the builder flattens the SQL before the dialect is known.
            final List<String> columns = mapChanges(using.columnNames(), DaoConditions::column);
            return columns == null ? using : new Using(columns);
        }
        return adaptCell(cell, cell.condition());
    }

    // ALL, ANY and SOME extend Cell or ComposableCell depending on the abacus-query version.
    // Both paths must rebuild the quantifier when its nested subquery changes.
    private Condition adaptCell(final Condition cell, final Condition operand) {
        final Condition inner = adapt(operand);
        if (inner == operand) {
            return cell;
        }
        return switch (cell.operator()) {
            case EXISTS -> Filters.exists((SubQuery) inner);
            case NOT_EXISTS -> Filters.notExists((SubQuery) inner);
            case ALL -> Filters.all((SubQuery) inner);
            case ANY -> Filters.any((SubQuery) inner);
            case SOME -> Filters.some((SubQuery) inner);
            case HAVING -> Filters.having(inner);
            case GROUP_BY -> Filters.groupBy(inner);
            case ORDER_BY -> Filters.orderBy(inner);
            case ON -> Filters.on(inner);
            case UNION -> Filters.union((SubQuery) inner);
            case UNION_ALL -> Filters.unionAll((SubQuery) inner);
            case INTERSECT -> Filters.intersect((SubQuery) inner);
            case EXCEPT -> Filters.except((SubQuery) inner);
            case MINUS -> Filters.minus((SubQuery) inner);
            default -> cell;
        };
    }

    private Condition join(final Join join) {
        // A comment after a table or alias can hide the ON clause and everything after it.
        // CROSS and NATURAL joins have the same risk even though they have no ON predicate.
        final List<String> tables = mapChanges(join.joinEntities(), DaoConditions::table);
        final Condition inner = adapt(join.condition());
        if (inner == join.condition() && tables == null) {
            return join;
        }
        final List<String> names = tables == null ? join.joinEntities() : tables;
        // A join checks its ON predicate again, which would read an application operand once more.
        final Condition on = inner == null || inner != join.condition() || inner instanceof Using ? inner : settledJoinCondition(inner, join.operator());
        return switch (join.operator()) {
            case JOIN -> Filters.join(names, on);
            case LEFT_JOIN -> Filters.leftJoin(names, on);
            case RIGHT_JOIN -> Filters.rightJoin(names, on);
            case FULL_JOIN -> Filters.fullJoin(names, on);
            case INNER_JOIN -> Filters.innerJoin(names, on);
            case CROSS_JOIN -> Filters.crossJoin(names);
            case NATURAL_JOIN -> Filters.naturalJoin(names);
            default -> join;
        };
    }

    private static Condition settledJoinCondition(final Condition condition, final Operator operator) {
        if (!(condition instanceof final On on)) {
            return new Snapshots().of(condition, operator);
        }
        final boolean exact = on.getClass() == On.class;
        // The join reads the predicate of an application ON only when it reports the ON operator.
        // Otherwise leave it to the join, which rejects it.
        if (!exact && on.operator() != Operator.ON) {
            return on;
        }
        // Capture an application ON through one read of its predicate, as the builder would,
        // because the join and the builder each read it again.
        final Condition predicate = on.condition();
        if (predicate == null) {
            return on;
        }
        final Condition snapshot = new Snapshots().of(predicate, Operator.ON);
        return exact && snapshot == predicate ? on : Filters.on(snapshot);
    }

    // Captures an application ALL, ANY or SOME through one read of its operator and subquery, as the
    // builder would. A value with mismatched accessors is left for the constructor to reject.
    private static Object capturedQuantifier(final Object value) {
        if (!(value instanceof final Condition condition) || isBuiltIn(condition)) {
            return value;
        }
        if (condition instanceof final All all && all.operator() == Operator.ALL && all.condition() instanceof final SubQuery query) {
            return Filters.all(query);
        } else if (condition instanceof final Any any && any.operator() == Operator.ANY && any.condition() instanceof final SubQuery query) {
            return Filters.any(query);
        } else if (condition instanceof final Some some && some.operator() == Operator.SOME && some.condition() instanceof final SubQuery query) {
            return Filters.some(query);
        }
        return value;
    }

    // Criteria checks the operand of each WHERE, GROUP BY, HAVING and ORDER BY again, and the builder
    // reads it once more to render. Capture an application clause or operand once, as the builder would.
    private static Condition capturedClause(final Clause clause, final Snapshots snapshots) {
        if (!isBuiltIn(clause)) {
            final Operator operator = clause.operator();
            if (operator == Operator.HAVING && clause instanceof Having) {
                final Condition operand = clause.condition();
                // Return the clause untouched when null so Criteria validation rejects it with IllegalArgumentException.
                return operand == null ? clause : Filters.having(snapshots.of(operand, operator));
            } else if (operator == Operator.GROUP_BY && clause instanceof GroupBy) {
                return Filters.groupBy(AbstractCondition.snapshotSortOperand(clause, operator, null));
            } else if (operator == Operator.ORDER_BY && clause instanceof OrderBy) {
                return Filters.orderBy(AbstractCondition.snapshotSortOperand(clause, operator, null));
            }
            // Other application clauses are left to Criteria, which checks their roles.
            return clause;
        }
        final Condition operand = clause.condition();
        if (clause instanceof Where || clause instanceof Having) {
            final Condition snapshot = snapshots.of(operand, clause.operator());
            if (snapshot == operand) {
                return clause;
            }
            return clause instanceof Where ? Filters.where(snapshot) : Filters.having(snapshot);
        } else if ((clause instanceof GroupBy || clause instanceof OrderBy) && operand != null) {
            if (operand instanceof SqlExpression) {
                if (!isBuiltIn(operand)) {
                    final Condition snapshot = AbstractCondition.snapshotSortOperand(clause, clause.operator(), null);
                    return clause instanceof GroupBy ? Filters.groupBy(snapshot) : Filters.orderBy(snapshot);
                }
            } else {
                // Built-in Junction/Not wrappers can still contain custom operands that Criteria re-validates.
                final Condition snapshot = snapshots.of(operand, clause.operator());
                if (snapshot != operand) {
                    return clause instanceof GroupBy ? Filters.groupBy(snapshot) : Filters.orderBy(snapshot);
                }
            }
        }
        return clause;
    }

    /** Returns a copy on the first change, or null when all original elements can be reused. */
    private <T> List<T> mapChanges(final List<? extends T> values, final BiFunction<DaoConditions, T, T> mapper) {
        List<T> copy = null;
        for (int i = 0; i < values.size(); i++) {
            final T value = values.get(i);
            final T next = mapper.apply(this, value);
            if (value != next) {
                if (copy == null) {
                    copy = new ArrayList<>(values);
                }
                copy.set(i, next);
            }
        }
        return copy;
    }
}
