/*
 * Copyright (c) 2021, Haiyang Li.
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
package com.landawn.abacus.jdbc.annotation;

import com.landawn.abacus.annotation.Beta;

/**
 * Defines how DAO results are copied when stored in or retrieved from a cache.
 *
 * <p><strong>Note:</strong> Marked {@link Beta} along with {@link Cache}, {@link CacheResult},
 * and {@link RefreshCache}.</p>
 *
 * <p>{@link #KRYO} and {@link #JSON} share a value instead of copying it only when it is known to be deeply
 * immutable:</p>
 * <ul>
 *   <li>{@code null}, {@code String}, boxed primitives, {@link java.util.UUID} and {@code Enum} constants;</li>
 *   <li>{@link java.math.BigInteger} and {@link java.math.BigDecimal}, but not their subclasses;</li>
 *   <li>primitive optional wrappers ({@code java.util.OptionalInt}/{@code OptionalLong}/{@code OptionalDouble} and
 *       the Abacus {@code u.OptionalBoolean} through {@code u.OptionalDouble});</li>
 *   <li>empty {@code Optional}/{@code Nullable} wrappers, and {@code Nullable} wrappers holding {@code null};</li>
 *   <li>a {@link com.landawn.abacus.jdbc.Jdbc.OutParamResult} whose output values all belong to this list;</li>
 *   <li>with {@link #JSON} only: {@code java.time} values, and top-level {@code Optional}/{@code Nullable} wrappers
 *       holding a value of this list.</li>
 * </ul>
 *
 * <p>All other values are copied. This includes {@link com.landawn.abacus.util.Immutable} implementations (such as
 * {@code ImmutableList}, {@code ImmutableEntry} or user-defined types), which may wrap mutable elements or state, and
 * mutable procedure outputs, whether returned directly, combined with result sets or wrapped in an optional or
 * nullable value. Results with live JDBC handles are not cached (see {@link CacheResult}).</p>
 *
 * @see CacheResult#serialization()
 */
@Beta
public enum CacheSerialization {
    /** Stores and returns direct object references without serialization. */
    NONE,

    /**
     * Uses Kryo to deep-copy cached values that require copying. Requires Kryo on the classpath and
     * successful initialization of the underlying parser. If it is unavailable, DAO creation still
     * succeeds and the failure surfaces at invocation time &mdash; the
     * first attempt to cache a value that needs copying throws {@code UnsupportedOperationException}
     * whose message quotes the failure and states whether Kryo is missing, one of its dependencies is missing,
     * or Kryo is present but its parser failed to initialize.
     *
     * <p>Library {@code ImmutableCollection}/{@code ImmutableList}/{@code ImmutableSet} and immutable map
     * families are copied with their elements, keys and values, including nested containers and references
     * back to the root. Their runtime types and backing-container equality policies are retained. Shared
     * references and cycles follow Kryo's copying rules. Sorted containers, including
     * {@code PriorityQueue} and {@code PriorityBlockingQueue}, retain their comparator instance; {@code BiMap} retains
     * its map-factory instances.
     * The following JDK wrappers and views are adapted the same way, so they are copied as views over their
     * copied backing containers rather than handed to Kryo's field serializer:</p>
     * <ul>
     *   <li>{@code Collections.unmodifiable*} and {@code Collections.synchronized*} wrappers, and
     *       {@code Collections.newSetFromMap} sets</li>
     *   <li>{@code ArrayList}/{@code AbstractList} {@code subList} views, and the {@code reversed()} views that
     *       {@link java.util.List} itself provides for random-access lists such as {@code ArrayList}, {@code Arrays.asList}
     *       and {@code List.of}, as well as {@link java.util.concurrent.CopyOnWriteArrayList#reversed()}.
     *       The reversed view of {@code LinkedList} is unsupported.</li>
     *   <li>{@code TreeMap} {@code headMap}/{@code subMap}/{@code tailMap} and {@code descendingMap} views</li>
     *   <li>{@code keySet()}, {@code values()} and {@code entrySet()} views of {@code HashMap},
     *       {@code LinkedHashMap}, {@code TreeMap} (and of its views above), {@code ConcurrentHashMap},
     *       {@code ConcurrentSkipListMap} (not of its sub-map and descending views), {@code EnumMap} and
     *       {@code Map.of}</li>
     *   <li>{@link java.util.Map#entry(Object, Object)} entries (of the other JDK or library {@code Map.Entry}
     *       implementations, only {@code ImmutableEntry} is supported)</li>
     * </ul>
     *
     * <p>Repeated references to a {@code List.of}, {@code Set.of}, {@code Map.of} or
     * {@code Collections.singleton*} result share the finished immutable copy, including inside other
     * collections and arrays. Lists produced by {@link java.util.stream.Stream#toList()} retain their
     * support for nulls even when all elements are non-null. A cycle that requires an immutable
     * factory result before its elements are copied fails with {@code UnsupportedOperationException},
     * which Kryo may wrap when copying a bean field. Common mutable maps such as {@link java.util.LinkedHashMap}
     * and {@link java.util.TreeMap} support references back to the map from its entries and views.
     * A {@code LinkedHashMap} preserves insertion order or access order, including through its live views.
     * An {@link java.util.EnumMap} keeps its key type, even when it is empty.
     * These factory and map adapters use public JDK APIs.</p>
     *
     * <p>The adapter for these wrappers and views requires Kryo's {@code sun.misc.Unsafe} support, without additional
     * module-open flags. Both Kryo's Unsafe setting and the JVM's permission to perform Unsafe memory-access
     * operations are required. Disabling Kryo's support or denying those operations, for example with
     * {@code --sun-misc-unsafe-memory-access=deny}, makes adapted-wrapper copying throw
     * {@code UnsupportedOperationException}. The adapter checks these capabilities lazily and retains the
     * cause when an operation is rejected. The underlying parser may also report Kryo unavailable because
     * its own initialization fails under the runtime settings; ordinary copying retains that parser's
     * existing requirements.</p>
     *
     * <p>Custom application serializers take precedence. Class/ID-only registrations of library immutable wrappers are supported;
     * explicitly registered application subclasses need a suitable application serializer. Other object
     * types and backing containers must be supported by Kryo.</p>
     *
     * <p>A JDBC {@link java.sql.Timestamp} retains its nanoseconds in both keys and copies. The DAO adapts
     * Kryo's stock date serializer only in its own parsers, preserving application-provided serializers.
     * A driver's subclass of {@code Timestamp}, {@link java.sql.Date} or {@link java.sql.Time}, such as pgjdbc's
     * {@code PGTimestamp}, is copied by its {@code clone()}, and a call with an argument that is or holds one is not cached,
     * because the state it adds (a time zone) is unknown to the key.
     * A {@link java.util.UUID}, for which Kryo installs no serializer, is adapted the same way, so that it needs no
     * {@code --add-opens java.base/java.util=ALL-UNNAMED}.</p>
     *
     * <p>The DAO's default record copier calls the record accessors, copies the components in the same
     * object graph, and invokes the canonical constructor. This isolates mutable components and retains
     * shared references. For example, a map and its adapted view still share one backing map within each
     * cache snapshot. The accessors and constructor must be accessible and support reconstruction from
     * the copied values. A cycle requiring a reference to a record before its constructor can run fails
     * with {@code UnsupportedOperationException}. Explicit record registrations retain their configured
     * serializer. Kryo's own stock record serializer shares the record unchanged, so a record registered
     * by class or ID alone should have only deeply immutable components.</p>
     */
    KRYO,

    /**
     * Uses JSON to deep-copy cached values that require copying. JSON does not preserve shared object identity,
     * does not support cyclic result graphs, and can change the Java type or precision of some values, as
     * described below. Use {@link #KRYO} or {@link #NONE} when a result must keep them.
     *
     * <p><b>Element, key and value types.</b> The top-level copy is rebuilt as the value's runtime class, using the element, key/value or wrapped types
     * declared by the DAO method's generic return type (for example {@code List<User>},
     * {@code Map<Long, User>} or {@code u.Optional<User>}). For {@link MappedByKey} and {@link MergedById},
     * the copy uses the DAO entity type and, for a map, its key property's type even when the method
     * declares supertypes. A procedure that returns rows alongside output parameters uses each
     * tuple component's declared row type, including nested lists for multiple result sets.
     * Where the declared return type does not resolve these
     * types beyond {@code Object} (for example, it uses a type variable of the method, or one the DAO interface does
     * not bind), the value held by an optional/nullable wrapper uses its runtime class, and collection elements and
     * map keys/values use their common runtime class when all non-null values have the same class. Otherwise the
     * unresolved types fall back to the serializer's defaults; nested generic type arguments cannot be recovered from
     * runtime classes alone.</p>
     *
     * <p><b>Beans in unresolved positions.</b> Beans that are elements or map values of the top-level collection or map are copied as beans also when they do
     * not share one class and their declared type is not resolved beyond {@code Object} (a type variable, a wildcard,
     * {@code Object}, or a raw collection or map): each is then copied as its own runtime class, with the properties of
     * that class, element by element, and the other elements keep the serializer's defaults. The same holds, at any depth
     * of the result's collection, map or optional/nullable container tree, for a position declared through a type variable
     * that the DAO interface binds to an abstract class or an interface (for example a {@code List<T>},
     * {@code Map<String, List<T>>} or {@code List<Optional<T>>} inherited from a generic base interface, with {@code T}
     * bound to an abstract class and the elements being instances of several subclasses), and for a position declared as
     * a wildcard of a type variable that the DAO interface binds to a bean class
     * ({@code Map<String, List<? extends T>>}). Only a bean whose class the JSON parser cannot construct (an anonymous
     * class, or one without a no-argument constructor, an all-arguments constructor or a builder) comes back as a
     * {@code Map} of its properties there, also when all the beans are of that class, and so does such a bean held by
     * an optional/nullable wrapper whose value type is not resolved. Outside the mapped and merged results
     * described above, a position declared as a concrete bean class is read as that class, whatever subclass
     * an element has. A bean in any other unresolved position below the
     * top-level container keeps the serializer's defaults (generally a {@code Map}). So do the elements of an array of
     * a type variable that the DAO interface binds to an abstract class or an interface ({@code List<T[]>}), which is
     * read as an {@code Object[]}.</p>
     *
     * <p><b>Type variables.</b> A position declared through a type variable that the DAO interface binds to a concrete class is read as that
     * class, with one exception, at any depth of the result's collection, map or optional/nullable container tree: the
     * elements of a collection (the values of a map, or the value held by an optional/nullable wrapper) that all have
     * the same subclass of the bound class are read as that subclass, with its properties, if the JSON parser can
     * construct it; elements of different subclasses are read as the bound class. Likewise, where the type variable is
     * bound to a parameterized collection or map type (for example {@code T} bound to {@code Map<String, Object>} or
     * {@code Set<String>}), elements that all have the same class are rebuilt as that class (for example as
     * {@code LinkedHashMap}s or {@code TreeSet}s, iterating like the source), with the element, key and value types of
     * the bound type, if the parser can construct it; otherwise they are read as the bound type (as the serializer's
     * default container for it, such as a {@code HashMap}).</p>
     *
     * <p>A type variable bound to another parameterized type counts as bound to its class in these rules when the JSON
     * parser reads that class as a bean or has no type for it (for example {@code T} bound to {@code Box<String>}, to an
     * abstract {@code ABox<String>} or to {@code Comparable<Long>}); one bound to a parameterized type the parser reads
     * itself (for example {@code Map.Entry<String, Long>}) is read as that type, with its type arguments. A result
     * declared as such a type variable itself ({@code R get()} with {@code R} bound to {@code Box<String>}) is read as
     * its own class if that is a subclass of the bound class the parser can construct, otherwise as the bound type. A
     * result whose declared type the parser cannot read it as (an abstract class, or an interface it has no type for,
     * such as {@code Comparable<Long>}), bound or declared directly, is rebuilt as its runtime class.</p>
     *
     * <p><b>Containers the parser cannot construct.</b> Some collection and map classes cannot be constructed by the
     * JSON parser: classes that are not public, such as those of {@code List.of(...)}, a JDK stream's {@code toList()},
     * {@code Arrays.asList(...)}, a {@code Collections.unmodifiable*} view or {@code Collections.asLifoQueue(...)},
     * and public JDK classes without a no-argument constructor, such as {@code ArrayBlockingQueue}. A top-level
     * collection or map of such a class is rebuilt instead as the first of these default containers that the method's
     * return type accepts, iterating like the source. The default containers also apply to
     * {@code Collections.emptyList()}, {@code Collections.emptySet()} and {@code Collections.emptyMap()},
     * even when the JVM opens {@code java.util} to reflection.</p>
     * <ul>
     *   <li>collection: {@code ArrayList}, else {@code LinkedList} (for a declared {@code Queue} or {@code Deque}), else
     *       {@code LinkedBlockingDeque} (for a declared {@code BlockingQueue} or {@code BlockingDeque})</li>
     *   <li>set: {@code LinkedHashSet}</li>
     *   <li>sorted set: {@code TreeSet} with the source's comparator</li>
     *   <li>map: {@code LinkedHashMap}</li>
     *   <li>sorted map: {@code TreeMap}, else {@code ConcurrentSkipListMap} (for a declared
     *       {@code ConcurrentNavigableMap}, such as a {@code descendingMap()} view), with the source's comparator</li>
     *   <li>library {@code ImmutableCollection} that is not a {@code Set} (for example the one
     *       {@code N.slice(Collection, int, int)} returns for a collection that is not a {@code List}):
     *       {@code ImmutableList}</li>
     * </ul>
     * <p>The copy fails only if the return type accepts none of them, because it names the runtime class itself (for
     * example a declared {@code ArrayBlockingQueue} or {@code ConcurrentHashMap.KeySetView}). The same rules apply to
     * such a container held by an optional/nullable wrapper, at any nesting level, if the wrapper's declared value type
     * is not resolved beyond {@code Object}, or is a type variable that the DAO interface binds
     * to a parameterized collection or map type accepting that container.</p>
     *
     * <p><b>Enum containers.</b> An {@code EnumSet},
     * as the result, as a wrapper's value or anywhere in a container, is copied as an {@code EnumSet} holding the same
     * enum constants, and an {@code EnumMap} in any of those positions is likewise copied as an {@code EnumMap} of the
     * same key type with JSON-copied values (also where a plain {@code Map} or {@code Object} is declared).</p>
     *
     * <p><b>Optional and nullable wrappers.</b> Through arrays, collections, maps and nested wrappers, the copy preserves each
     * {@code java.util.Optional}, {@code u.Optional} and {@code u.Nullable} and copies its contents.
     * An empty outer wrapper stays distinct from a present wrapper holding an empty one. A
     * {@code u.Nullable} also distinguishes a present SQL {@code NULL} from no row. A null reference
     * in a slot declared as {@code u.Nullable} follows the parser's convention and becomes an empty
     * wrapper. Bean properties still follow the JSON parser's own rules.</p>
     *
     * <p><b>Datasets and untyped values.</b> A {@code Dataset} is copied together with its column types (the common
     * class of each column's non-null
     * values). Other values typed only as {@code Object}, such as the values of a {@code Map<String, Object>} row,
     * are read back with the JSON parser's default types (for example, a {@code Long} id may come back as an
     * {@code Integer}) unless the runtime-class fallback above applies to them.</p>
     *
     * <p><b>Dates and times.</b> A {@code java.util.Date} keeps its milliseconds. The cache clones custom date subclasses
     * to preserve their runtime class, including in collections, map values and nested optional or nullable wrappers.
     * Any extra fields follow the subclass's {@code clone()} behavior, and a {@code clone()} that throws fails the call.
     * Beans and {@code Dataset} values are copied by the JSON parser, which reads a custom date subclass back as its
     * standard date type. A bean property declared as such a subclass therefore fails the call; declare it as the
     * standard type instead. A date that is a map key inside a bean property, or a map
     * key whose key type does not resolve to a date type (for example in a nested, unsorted {@code Map<Object, V>}:
     * only the top-level map and sorted maps fall back to the keys' common runtime class), is still copied through
     * its string form, which has whole seconds only (an untyped key comes back as that {@code String}).</p>
     *
     * <p>A {@code java.sql.Timestamp}, a {@code Calendar} or a {@code java.time} value ({@code Instant},
     * {@code LocalDate}/{@code LocalTime}/{@code LocalDateTime}, {@code ZonedDateTime}, {@code OffsetDateTime},
     * {@code Duration}, ...) is copied exactly, keeping its nanos, time zone or offset and its runtime class, as the
     * result itself, as the value held by an optional/nullable wrapper, and as an element, map key or map value
     * anywhere in the result's array, collection, map or optional/nullable container tree, whatever the declared type
     * at that position (even {@code Object}): a {@code Timestamp} or {@code Calendar} is cloned, and a
     * {@code java.time} value, being immutable, is shared as-is.</p>
     *
     * <p>Values the JSON parser copies itself keep its date/time
     * handling: in a bean property (also inside a bean nested in that container tree) or among the values of a
     * {@code Dataset}, a {@code Calendar}, {@code ZonedDateTime}, {@code OffsetDateTime} or {@code Instant} is written
     * as epoch milliseconds, so it loses any sub-millisecond part, and a {@code Calendar}, {@code ZonedDateTime} or
     * {@code OffsetDateTime} comes back in the JVM default time zone; a {@code Timestamp} loses its sub-millisecond
     * nanos; and a {@code java.time} type the parser cannot write (for example {@code OffsetTime}, {@code Period} or
     * {@code YearMonth}) fails the copy.</p>
     *
     * <p><b>Sorted containers and comparators.</b> Supported standard and library sorted sets and maps, {@link java.util.PriorityQueue} and
     * {@link java.util.concurrent.PriorityBlockingQueue} reached through the result's array, collection,
     * map or optional/nullable container tree retain their comparator instance while their contents are copied.
     * Supported library immutable container wrappers are retained when required by the declared type or the
     * root runtime type; plain {@code ImmutableSet}, {@code ImmutableMap} and {@code ImmutableBiMap} copies keep
     * the source's iteration order, as their own factories do. The comparator is shared as an ordering policy and
     * must remain stable; its own mutable state is not cloned. This also preserves comparator-distinct entries and
     * supports keys or elements that do not implement {@link Comparable}. Nested containers use their declared
     * generic types where available; unresolved comparison keys or elements use a common runtime type when
     * possible so that they remain compatible with the comparator.</p>
     *
     * <p>For a custom sorted set, sorted map or priority queue with a comparator, the copy can use a
     * {@link java.util.TreeSet}, {@link java.util.TreeMap}, {@link java.util.PriorityQueue} or
     * {@link java.util.concurrent.PriorityBlockingQueue} with that comparator if the declared collection
     * or map type accepts it. This also applies to values held by an optional or nullable wrapper.
     * When the copy must retain a custom concrete class, it uses the JSON parser's constructor rules and
     * retains the comparator and other state initialized by its constructor. A fresh comparator instance
     * is allowed. For custom sorted sets and maps, each copy checks its size and compares corresponding
     * source and copied keys/elements in iteration order using the source comparator (or natural ordering).
     * Detected changes in size, comparison keys or order, or an inability to verify the copied values, cause
     * {@code UnsupportedOperationException}. This validates the current contents, not comparator equivalence
     * for other values; copied values must be accepted by the source comparator. Arbitrary subclass fields
     * are not copied beyond the parser's existing behavior. Natural ordering alone does not require
     * the comparator-preserving copy path, except for a sorted container or priority queue held by a top-level
     * optional/nullable wrapper whose element (key) type is not resolved: its elements (keys) are read as their common
     * runtime class.</p>
     *
     * <p><b>Null map keys.</b> JSON writes map keys as strings. A {@code null} key of a map reached through the result's array,
     * collection, map or optional/nullable container tree is copied as a {@code null} key, rather than read back
     * as the String {@code "null"} (or rejected by a non-String key type such as {@code Integer}).</p>
     *
     * <p>Bean properties and other values handled directly by the JSON parser retain that parser's existing
     * behavior, including its limitations for custom comparators inside bean properties.</p>
     */
    JSON
}
