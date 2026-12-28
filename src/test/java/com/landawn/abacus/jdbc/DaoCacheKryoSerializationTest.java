package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.invoke.MethodHandles;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.parser.ParserFactory;
import com.landawn.abacus.util.ImmutableCollection;
import com.landawn.abacus.util.ImmutableEntry;
import com.landawn.abacus.util.ImmutableMap;

/**
 * Tests for Kryo-backed DAO cache copying: container/view copying, comparator preservation,
 * class-loader lifecycle of copy layouts and cached values, and unavailability diagnostics.
 */
class DaoCacheKryoSerializationTest extends TestBase {

    @TempDir
    Path directory;

    /** A driver's date class with a time zone of its own, like pgjdbc's PGTimestamp. */
    private static final class ZonedTimestamp extends java.sql.Timestamp {
        private static final long serialVersionUID = 1L;
        private final String zone;

        ZonedTimestamp(final long time, final int nanos, final String zone) {
            super(time);
            setNanos(nanos);
            this.zone = zone;
        }
    }

    // ---- Container & view copying ----

    @Nested
    @Tag("integration")
    @TestInstance(Lifecycle.PER_CLASS)
    class ContainerViewCopy {
        private com.zaxxer.hikari.HikariDataSource dataSource;
        private ViewDao dao;

        @BeforeAll
        void setUp() {
            dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:kryo_container_view_copy", "sa", "");
            dao = JdbcUtil.createDao(ViewDao.class, dataSource);
        }

        @AfterAll
        void tearDown() {
            dataSource.close();
            viewResult = null;
        }

        @SuppressWarnings("unchecked")
        private <T> T cached(final T source) {
            viewResult = source;

            try (var scope = JdbcUtil.openDaoCacheScope()) {
                assertSame(source, dao.getResult());
                viewResult = null;
                final T copy = (T) dao.getResult();
                assertNotSame(source, copy);
                assertSame(source.getClass(), copy.getClass());
                return copy;
            }
        }

        List<Collection<?>> views() {
            final List<Collection<?>> views = new ArrayList<>();
            final Map<Integer, String> entries = new LinkedHashMap<>();
            entries.put(3, "c");
            entries.put(1, "a");
            entries.put(2, "b");

            for (final Map<Integer, String> map : List.of(new HashMap<>(entries), entries, new TreeMap<>(entries), new ConcurrentHashMap<>(entries),
                    Map.of(1, "a"), Map.copyOf(entries), ImmutableMap.wrap(entries), Collections.unmodifiableMap(entries),
                    Collections.synchronizedMap(entries))) {
                views.add(map.keySet());
                views.add(map.values());
            }

            for (final Map<Integer, String> map : List.of(new HashMap<>(entries), entries, new TreeMap<>(entries), new ConcurrentHashMap<>(entries))) {
                views.add(map.entrySet());
            }

            final EnumMap<TimeUnit, String> enumMap = new EnumMap<>(Map.of(TimeUnit.HOURS, "h", TimeUnit.DAYS, "d"));
            for (final Map<?, String> map : List.of(new ConcurrentSkipListMap<>(entries), enumMap, new EnumMap<TimeUnit, String>(TimeUnit.class))) {
                views.add(map.keySet());
                views.add(map.values());
                views.add(map.entrySet());
            }

            // The single entry of Map.of(k, v) is a JDK-internal class of its own, as are the entry sets of a TreeMap's views.
            views.add(Map.of(1, "a").entrySet());
            views.add(Map.copyOf(entries).entrySet());
            views.add(List.of(Map.entry(1, "a")));

            final TreeMap<Integer, String> tree = new TreeMap<>(entries);
            for (final Map<Integer, String> map : List.of(tree.headMap(3), tree.subMap(1, true, 2, true), tree.tailMap(2), tree.descendingMap())) {
                views.add(map.keySet());
                views.add(map.values());
                views.add(map.entrySet());
            }

            final List<String> list = new ArrayList<>(entries.values());
            views.add(list.reversed());
            views.add(List.copyOf(list).reversed());
            views.add(java.util.Arrays.asList(1, 2, 3).reversed());
            views.add(new CopyOnWriteArrayList<>(entries.values()).reversed());
            views.add(Collections.synchronizedList(list));
            views.add(Collections.synchronizedSortedSet(new java.util.TreeSet<>(list)));
            views.add(Collections.synchronizedCollection(list));
            return views;
        }

        @ParameterizedTest
        @MethodSource("views")
        void collectionViewIsCachedAndCopied(final Collection<?> view) {
            final List<Object> expected = new ArrayList<>(view);

            assertEquals(expected, new ArrayList<>(cached(view)));
        }

        @Test
        void reversedCopyOnWriteListRetainsTheCopiedBackingListAndAliases() {
            final List<Integer> base = new CopyOnWriteArrayList<>(List.of(1, 2));
            final List<Integer> view = base.reversed();
            for (final boolean viewFirst : new boolean[] { true, false }) {
                final List<List<Integer>> graph = cached(new ArrayList<>(viewFirst ? List.of(view, base, view) : List.of(base, view, view)));
                final List<Integer> copiedBase = graph.get(viewFirst ? 1 : 0);
                final List<Integer> copiedView = graph.get(2);
                assertSame(graph.get(viewFirst ? 0 : 1), copiedView);
                assertSame(copiedBase, copiedView.reversed());
                copiedView.addFirst(3);
                assertEquals(List.of(1, 2, 3), copiedBase);
                copiedBase.set(0, 4);
                assertEquals(List.of(3, 2, 4), copiedView);
                assertEquals(List.of(1, 2), base);
            }
        }

        @Test
        void reversedCopyOnWriteListMayContainTheViewItself() {
            final List<Object> view = new CopyOnWriteArrayList<>().reversed();
            view.add(view);
            final List<Object> copy = cached(view);
            assertSame(copy, copy.getFirst());
            assertSame(copy, copy.reversed().getFirst());
        }

        @Test
        void aReversedLinkedListIsStillUnsupported() {
            viewResult = new java.util.LinkedList<>(List.of(1, 2)).reversed();
            try (var scope = JdbcUtil.openDaoCacheScope()) {
                final RuntimeException failure = assertThrows(RuntimeException.class, () -> dao.getResult());
                assertTrue(failure.toString().contains("KryoException"), failure.toString());
            }
        }

        @Test
        void copiedViewIsDetachedFromItsSource() {
            final Map<String, List<Integer>> map = new LinkedHashMap<>();
            map.put("a", new ArrayList<>(List.of(1)));
            final Collection<List<Integer>> copy = cached(map.values());

            map.get("a").add(2);
            map.put("b", new ArrayList<>());

            assertEquals(List.of(List.of(1)), new ArrayList<>(copy));
        }

        @Test
        void copiedEntrySetOfATreeMapViewIsDetachedAndKeepsItsBounds() {
            final TreeMap<Integer, List<Integer>> tree = new TreeMap<>(Map.of(1, new ArrayList<>(List.of(1)), 5, new ArrayList<>(List.of(5))));
            final java.util.Set<Map.Entry<Integer, List<Integer>>> copy = cached(tree.headMap(3).entrySet());

            tree.get(1).add(2);
            tree.put(2, new ArrayList<>());

            assertEquals(Map.of(1, List.of(1)).entrySet(), copy);
            assertEquals(1, copy.size());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void linkedMapAndItsViewsKeepTheOriginalOrderingPolicy(final boolean accessOrder) {
            final Map<Integer, String> source = new LinkedHashMap<>(16, 0.75f, accessOrder);
            source.put(1, "one");
            source.put(2, "two");
            final List<Object> graph = cached(new ArrayList<>(List.of(source, source.keySet(), source.values(), source.entrySet())));
            final Map<?, ?> copy = (Map<?, ?>) graph.get(0);
            assertEquals("one", copy.get(1));
            final List<Integer> expected = accessOrder ? List.of(2, 1) : List.of(1, 2);
            assertEquals(expected, new ArrayList<>(copy.keySet()));
            assertEquals(expected, new ArrayList<>((Collection<?>) graph.get(1)));
            assertEquals(new ArrayList<>(copy.values()), new ArrayList<>((Collection<?>) graph.get(2)));
            assertEquals(new ArrayList<>(copy.entrySet()), new ArrayList<>((Collection<?>) graph.get(3)));
            assertEquals(List.of(1, 2), new ArrayList<>(source.keySet()));
        }

        @Test
        void enumMapKeepsItsKeyTypeAndIsCopiedDeeply() {
            final EnumMap<TimeUnit, List<Integer>> source = new EnumMap<>(TimeUnit.class);
            source.put(TimeUnit.HOURS, new ArrayList<>(List.of(1)));
            source.put(TimeUnit.DAYS, null);
            final EnumMap<TimeUnit, List<Integer>> copy = cached(source);

            source.get(TimeUnit.HOURS).add(2);

            final Map<TimeUnit, List<Integer>> expected = new HashMap<>();
            expected.put(TimeUnit.HOURS, List.of(1));
            expected.put(TimeUnit.DAYS, null);
            assertEquals(expected, copy);

            final EnumMap<TimeUnit, List<Integer>> empty = cached(new EnumMap<>(TimeUnit.class));
            empty.put(TimeUnit.DAYS, List.of());
            assertEquals(1, empty.size());
        }

        @Test
        void copiedEnumMapViewsAreDetachedFromTheirSource() {
            final EnumMap<TimeUnit, List<Integer>> source = new EnumMap<>(TimeUnit.class);
            source.put(TimeUnit.HOURS, new ArrayList<>(List.of(1)));
            final Collection<TimeUnit> keys = cached(source.keySet());
            final Collection<List<Integer>> values = cached(source.values());
            final Collection<Map.Entry<TimeUnit, List<Integer>>> entries = cached(source.entrySet());

            source.get(TimeUnit.HOURS).add(2);
            source.put(TimeUnit.DAYS, List.of());

            assertEquals(java.util.Set.of(TimeUnit.HOURS), keys);
            assertEquals(List.of(List.of(1)), new ArrayList<>(values));
            assertEquals(Map.of(TimeUnit.HOURS, List.of(1)).entrySet(), entries);
        }

        List<Collection<List<Integer>>> comparatorCollections() {
            // A List is not Comparable: only the comparator can order these elements.
            final java.util.Comparator<List<Integer>> largestFirst = java.util.Comparator.<List<Integer>> comparingInt(List::getFirst).reversed();
            final List<Collection<List<Integer>>> collections = List.of(new java.util.TreeSet<>(largestFirst), new ConcurrentSkipListSet<>(largestFirst),
                    new java.util.PriorityQueue<>(largestFirst), new PriorityBlockingQueue<>(3, largestFirst));

            for (final Collection<List<Integer>> collection : collections) {
                for (final int i : new int[] { 1, 3, 2 }) {
                    collection.add(new ArrayList<>(List.of(i)));
                }
            }

            return collections;
        }

        @ParameterizedTest
        @MethodSource("comparatorCollections")
        void sortedCollectionKeepsItsComparatorAndIsCopiedDeeply(final Collection<List<Integer>> source) {
            final Collection<List<Integer>> copy = cached(source);
            source.iterator().next().add(0);

            assertEquals(List.of(List.of(3), List.of(2), List.of(1)), drain(copy));
        }

        @Test
        void naturallyOrderedConcurrentCollectionsAreCopied() {
            assertEquals(List.of(1, 2, 3), new ArrayList<>(cached(new ConcurrentSkipListSet<>(List.of(3, 1, 2)))));
            // Its comparator is the reverse of the natural order, although the set was created without one.
            assertEquals(List.of(3, 2, 1), new ArrayList<>(cached(new ConcurrentSkipListSet<>(List.of(3, 1, 2)).descendingSet())));

            final PriorityBlockingQueue<Integer> empty = cached(new PriorityBlockingQueue<>());
            empty.addAll(List.of(2, 1));
            assertEquals(1, empty.poll());
        }

        @Test
        void immutableEntryIsCopiedDeeply() {
            final List<Integer> value = new ArrayList<>(List.of(1));
            final ImmutableEntry<String, List<Integer>> copy = cached(ImmutableEntry.of("a", value));

            value.add(2);

            assertEquals(Map.entry("a", List.of(1)), copy);
        }

        @Test
        void uuidValuesInsideAResultAreCopiedWithoutJavaUtilOpenedToReflection() {
            // Kryo installs no serializer for UUID, and its field serializer needs java.util opened to reflection: every call
            // of a method whose result held a UUID failed.
            final java.util.UUID id = new java.util.UUID(1, 2);
            final List<java.util.UUID> ids = cached(new ArrayList<>(List.of(id)));
            assertSame(id, ids.get(0), "an immutable UUID is shared");

            final Map<java.util.UUID, List<java.util.UUID>> byId = cached(new HashMap<>(Map.of(id, new ArrayList<>(List.of(id)))));
            assertEquals(Map.of(id, List.of(id)), byId);

            // The result of a single-value query for a UUID column.
            assertSame(id, cached(com.landawn.abacus.util.u.Nullable.of(id)).get());

            final UuidRow row = new UuidRow();
            row.setId(id);
            final List<UuidRow> rows = cached(new ArrayList<>(List.of(row)));
            assertNotSame(row, rows.get(0));
            assertEquals(id, rows.get(0).getId());
        }

        @Test
        void driverDateSubclassesAreClonedWithAllTheirState() {
            // Kryo rebuilt a date from its getTime(): the nanos and the zone were lost, and without a (long) constructor every
            // call failed.
            final ZonedTimestamp source = new ZonedTimestamp(1000, 123_456_789, "Z");
            for (final ZonedTimestamp copy : List.of(cached(source), cached(new ArrayList<>(List.of(source))).get(0),
                    (ZonedTimestamp) cached(new HashMap<String, Object>(Map.of("at", source))).get("at"))) {
                assertNotSame(source, copy);
                assertEquals(source, copy);
                assertEquals("Z", copy.zone);
            }

            assertEquals(new java.sql.Date(5), cached(new java.sql.Date(5)));
            assertEquals(new java.sql.Time(5), cached(new java.sql.Time(5)));
        }

        @Test
        void aClassOnlyRegistrationDoesNotReduceADateSubclassToItsMilliseconds() throws Exception {
            final var parser = com.landawn.abacus.parser.ParserFactory.createKryoParser();
            parser.register(ZonedTimestamp.class);
            final var envelope = Class.forName("com.landawn.abacus.jdbc.DaoImpl$KryoCacheCopy").getDeclaredConstructor(Object.class);
            envelope.setAccessible(true);
            final ZonedTimestamp source = new ZonedTimestamp(1000, 123_456_789, "Z");

            final ZonedTimestamp copy = (ZonedTimestamp) ((List<?>) parser.deepCopy(envelope.newInstance(new ArrayList<>(List.of(source))))).get(0);

            assertNotSame(source, copy);
            assertEquals(source, copy);
            assertEquals("Z", copy.zone);
        }

        @Test
        void callWithAUuidArgumentIsServedFromTheCache() {
            // No key could be built for a UUID argument without java.util opened to reflection: the call was never cached.
            final java.util.UUID id = new java.util.UUID(1, 2);
            viewResult = new ArrayList<>(List.of(1));

            try (var scope = JdbcUtil.openDaoCacheScope()) {
                assertEquals(List.of(1), dao.getResultById(id));
                viewResult = null;
                assertEquals(List.of(1), dao.getResultById(new java.util.UUID(1, 2)), "served from the cache");
                assertNull(dao.getResultById(new java.util.UUID(1, 3)), "another ID is another key");
            }
        }

        @Test
        void synchronizedMapIsCopied() {
            final Map<String, List<Integer>> source = Collections.synchronizedMap(new HashMap<>(Map.of("a", new ArrayList<>(List.of(1)))));
            final Map<String, List<Integer>> copy = cached(source);

            source.get("a").add(2);

            assertEquals(Map.of("a", List.of(1)), copy);
        }
    }

    private static Object viewResult;

    public static class Row {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    public static class UuidRow {
        private java.util.UUID id;

        public java.util.UUID getId() {
            return id;
        }

        public void setId(final java.util.UUID id) {
            this.id = id;
        }
    }

    public interface ViewDao extends NonUpdateCrudDao<Row, Long, ViewDao> {
        default Object getResult() {
            return viewResult;
        }

        default Object getResultById(final java.util.UUID id) {
            return viewResult;
        }
    }

    private static List<List<Integer>> drain(final Collection<List<Integer>> collection) {
        if (!(collection instanceof final java.util.Queue<List<Integer>> queue)) {
            return new ArrayList<>(collection);
        }

        final List<List<Integer>> elements = new ArrayList<>();
        while (!queue.isEmpty()) {
            elements.add(queue.poll());
        }
        return elements;
    }

    // ---- Copy layout class-loader lifecycle ----

    @Tag("integration")
    @Test
    void kryoCacheDoesNotKeepChildLibrariesOrApplicationValuesAlive() throws Exception {
        // The test log4j2.xml logs com.landawn.abacus at DEBUG, which by itself keeps the child-loaded classes reachable
        // through Log4j; error-level logging isolates the copy layouts.
        final Path quietLogging = directory.resolve("log4j2-quiet.xml");
        Files.writeString(quietLogging, "<Configuration status=\"OFF\"><Loggers><Root level=\"error\"/></Loggers></Configuration>");

        final Path output = directory.resolve("probe.log");
        final String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        final List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", executable).toString(), "-Xms16m", "-Xmx96m",
                "-XX:+UseSerialGC", "-XX:ActiveProcessorCount=2", "-XX:-DisableExplicitGC", "-Dlog4j2.configurationFile=" + quietLogging.toUri()));
        // Keep the test runtime's module access, which the Kryo parser needs to be available at all.
        final List<String> runtimeArguments = ManagementFactory.getRuntimeMXBean().getInputArguments();
        for (int i = 0; i < runtimeArguments.size(); i++) {
            final String argument = runtimeArguments.get(i);
            if (argument.startsWith("--add-opens=") || argument.startsWith("--add-exports=")) {
                command.add(argument);
            } else if (argument.equals("--add-opens") || argument.equals("--add-exports")) {
                command.add(argument);
                command.add(runtimeArguments.get(++i));
            }
        }
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), ChildLoadedDaoImplProbe.class.getName()));
        final Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();

        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS), "The probe did not finish");
            final String diagnostic = Files.readString(output);
            assertEquals(0, process.exitValue(), diagnostic);
            assertTrue(diagnostic.contains("CHILD-LOADED DAOIMPL KRYO COPY PROBE PASSED"), diagnostic);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void layoutOf_cachesByClassLoaderRelation() throws Exception {
        // Initialize Kryo's Util before UnsafeUtil, as the production code does: their static initializers are circular, and in
        // the other order Util.unsafe stays false for this JVM, which fails every later test copying a container with Kryo.
        assertTrue(com.esotericsoftware.kryo.util.Util.unsafe);
        final Class<?> serializerClass = Class.forName(DaoImpl.class.getName() + "$ImmutableContainerCopySerializer");
        final Constructor<?> constructor = serializerClass.getDeclaredConstructor();
        constructor.setAccessible(true);
        final Object serializer = constructor.newInstance();
        final Method layoutOf = serializerClass.getDeclaredMethod("layoutOf", Class.class);
        layoutOf.setAccessible(true);
        final Field layoutsField = serializerClass.getDeclaredField("layouts");
        layoutsField.setAccessible(true);
        final Map<Class<?>, ?> layouts = (Map<Class<?>, ?>) layoutsField.get(serializer);

        final Class<?> jdkView = Collections.unmodifiableList(new ArrayList<>()).getClass();
        final Object jdkLayout = layoutOf.invoke(serializer, jdkView);
        assertSame(jdkLayout, layoutOf.invoke(serializer, jdkView));
        assertSame(jdkLayout, layouts.get(jdkView));

        try (var bytes = KryoHiddenContainer.class.getResourceAsStream("KryoHiddenContainer.class")) {
            final Class<?> hidden = MethodHandles.lookup().defineHiddenClass(bytes.readAllBytes(), false).lookupClass();
            assertTrue(hidden.isHidden());
            assertSame(DaoImpl.class.getClassLoader(), hidden.getClassLoader());
            assertSame(layoutOf.invoke(serializer, hidden), layoutOf.invoke(serializer, hidden));
            assertFalse(layouts.containsKey(hidden), "A hidden wrapper can unload while its loader stays alive");
        }

        try (ProbeClassLoader descendant = new ProbeClassLoader(DaoImpl.class.getClassLoader());
             ProbeClassLoader unrelated = new ProbeClassLoader(null)) {
            final Class<?> descendantType = descendant.loadClass(KryoProbeContainer.class.getName());
            final Class<?> unrelatedType = unrelated.loadClass(KryoProbeContainer.class.getName());
            assertSame(descendant, descendantType.getClassLoader());
            assertSame(unrelated, unrelatedType.getClassLoader());

            assertSame(layoutOf.invoke(serializer, descendantType), layoutOf.invoke(serializer, descendantType));
            assertFalse(layouts.containsKey(descendantType), "a descendant loader's class must not be held by the strong map");

            assertNotSame(layoutOf.invoke(serializer, unrelatedType), layoutOf.invoke(serializer, unrelatedType));
            assertFalse(layouts.containsKey(unrelatedType), "an unrelated loader's class must not be cached");
        }
    }

    /** Defines its own copy of {@link KryoProbeContainer} and delegates every other class to {@code parent}. */
    private static final class ProbeClassLoader extends URLClassLoader {
        ProbeClassLoader(final ClassLoader parent) {
            super(new URL[0], parent);
        }

        @Override
        protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
            if (!KryoProbeContainer.class.getName().equals(name)) {
                return super.loadClass(name, resolve);
            }

            synchronized (getClassLoadingLock(name)) {
                final Class<?> loaded = findLoadedClass(name);

                if (loaded != null) {
                    return loaded;
                }

                final String resource = name.replace('.', '/') + ".class";

                try (java.io.InputStream in = KryoProbeContainer.class.getClassLoader().getResourceAsStream(resource)) {
                    final byte[] bytes = in.readAllBytes();
                    return defineClass(name, bytes, 0, bytes.length);
                } catch (final java.io.IOException e) {
                    throw new ClassNotFoundException(name, e);
                }
            }
        }
    }

    public static final class ChildLoadedDaoImplProbe {
        public static void main(final String[] args) throws Exception {
            copyUnmodifiableList(DaoImpl.class);

            assertReleased(copyThroughChildLoadedDaoImpl(), "the loader of a child-loaded DaoImpl after copying a JDK view and resolving parent methods");
            assertReleased(useChildValue(true), "the application loader after serializing an argument");
            assertReleased(useChildValue(false), "the application loader after copying a result");

            System.out.println("CHILD-LOADED DAOIMPL KRYO COPY PROBE PASSED");
        }

        private static void assertReleased(final WeakReference<ClassLoader> loader, final String description) throws InterruptedException {
            for (int attempt = 0; attempt < 50 && loader.get() != null; attempt++) {
                System.gc();
                Thread.sleep(20);
            }

            if (loader.get() != null) {
                throw new AssertionError("The cache retained " + description);
            }
        }

        private static WeakReference<ClassLoader> useChildValue(final boolean cacheKey) throws Exception {
            try (ProbeClassLoader loader = new ProbeClassLoader(DaoImpl.class.getClassLoader())) {
                final Class<?> beanType = loader.loadClass(KryoProbeContainer.class.getName());
                final Constructor<?> constructor = beanType.getDeclaredConstructor();
                constructor.setAccessible(true);
                final Object bean = constructor.newInstance();

                // Both roots are JDK containers. The child class is visible only once Kryo visits their contents.
                final List<?> graph = new ArrayList<>(List.of(bean));
                if (cacheKey) {
                    if (JdbcUtil.createCacheKey("items", "ItemDao.get", "1", new Object[] { graph }, JdbcUtil.logger) == null) {
                        throw new AssertionError("The application value could not be serialized");
                    }
                } else {
                    final List<?> copy = (List<?>) copyForCache(DaoImpl.class, graph);
                    if (copy.getFirst() == bean || copy.getFirst().getClass() != beanType) {
                        throw new AssertionError("The application value was not copied");
                    }
                }

                return new WeakReference<>(loader);
            }
        }

        private static WeakReference<ClassLoader> copyThroughChildLoadedDaoImpl() throws Exception {
            final URL classes = DaoImpl.class.getProtectionDomain().getCodeSource().getLocation();
            final URLClassLoader loader = new URLClassLoader(new URL[] { classes }, ChildLoadedDaoImplProbe.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                    if (!name.startsWith("com.landawn.abacus.jdbc.")) {
                        return super.loadClass(name, resolve);
                    }

                    synchronized (getClassLoadingLock(name)) {
                        final Class<?> loaded = findLoadedClass(name);
                        return loaded != null ? loaded : findClass(name);
                    }
                }
            };

            final Throwable[] failure = new Throwable[1];
            final Thread copier = new Thread(() -> {
                try {
                    final Class<?> daoImpl = loader.loadClass(DaoImpl.class.getName());

                    if (daoImpl.getClassLoader() != loader) {
                        throw new AssertionError("DaoImpl was not loaded by the child loader");
                    }

                    copyUnmodifiableList(daoImpl);

                    final Class<?> metadata = loader.loadClass(daoImpl.getName() + "$MethodMetadata");
                    final Method forMethod = metadata.getDeclaredMethod("forMethod", Method.class);
                    forMethod.setAccessible(true);
                    forMethod.invoke(null, AutoCloseable.class.getMethod("close"));
                    forMethod.invoke(null, SharedApi.class.getMethod("label"));
                } catch (final Throwable e) {
                    failure[0] = e;
                }
            });
            copier.start();
            copier.join();

            if (failure[0] != null) {
                throw new AssertionError(failure[0]);
            }

            loader.close();

            return new WeakReference<>(loader);
        }

        public interface SharedApi {
            default String label() {
                return "shared";
            }
        }

        private static void copyUnmodifiableList(final Class<?> daoImpl) throws Exception {
            final List<String> source = Collections.unmodifiableList(new ArrayList<>(List.of("a", "b")));
            final Object copy = copyForCache(daoImpl, source);

            if (copy == source || !source.equals(copy) || copy.getClass() != source.getClass()) {
                throw new AssertionError("Unexpected copy of the unmodifiable list: " + copy);
            }
        }

        private static Object copyForCache(final Class<?> daoImpl, final Object source) throws Exception {
            final Method copy = daoImpl.getDeclaredMethod("copyForKryoCache", Object.class);
            copy.setAccessible(true);
            return copy.invoke(null, source);
        }
    }

    // ---- Kryo unavailability diagnostics & cyclic cause chains ----

    private static final class Looping extends IllegalStateException {
        private static final long serialVersionUID = 1L;
        private Throwable next;

        Looping(final String message) {
            super(message);
        }

        @Override
        public synchronized Throwable getCause() {
            return next;
        }
    }

    private static Throwable causeCycle(final int length) {
        if (length == 0) {
            final Looping self = new Looping("self");
            self.next = self;
            return new IllegalStateException("wrapper", self);
        }
        final IllegalStateException[] links = new IllegalStateException[length];
        for (int i = 0; i < length; i++) {
            links[i] = new IllegalStateException("link " + i);
        }
        for (int i = 0; i < length; i++) {
            links[i].initCause(links[(i + 1) % length]);
        }
        return links[0];
    }

    @ParameterizedTest
    @ValueSource(strings = { "org/objenesis/Objenesis", "com/esotericsoftware/minlog/Log" })
    void missingTransitiveDependencyIsDistinguishedFromMissingKryo(final String dependency) throws Exception {
        final var diagnostic = DaoImpl.class.getDeclaredMethod("describeKryoUnavailability");
        diagnostic.setAccessible(true);
        Class.forName(DaoImpl.class.getName(), true, DaoImpl.class.getClassLoader());
        try (var parsers = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
            parsers.when(ParserFactory::createKryoParser).thenThrow(new IllegalStateException(new NoClassDefFoundError(dependency)));
            final String message = (String) diagnostic.invoke(null);
            assertTrue(message.contains("one of its dependencies is missing"), message);
            assertTrue(message.contains(dependency), message);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 2, 3 })
    void aCyclicCauseChainStillProducesADiagnostic(final int length) throws Exception {
        final var diagnostic = DaoImpl.class.getDeclaredMethod("describeKryoUnavailability");
        diagnostic.setAccessible(true);
        // Initialize DaoImpl first, so only the diagnostic itself sees the stubbed factory.
        Class.forName(DaoImpl.class.getName(), true, DaoImpl.class.getClassLoader());
        final Throwable failure = causeCycle(length);
        // Previously the walk to the root cause never ended for a loop of two or more causes.
        final String message = assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            try (var parsers = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
                parsers.when(ParserFactory::createKryoParser).thenThrow(failure);
                return String.valueOf(diagnostic.invoke(null));
            }
        });
        assertTrue(message.contains("parser failed to initialize"), message);
        assertTrue(message.contains(length == 0 ? "self" : "link "), message);
    }

    @Test
    void describeKryoUnavailability_distinguishesInitErrorsMissingKryoSecurityAndRecovery() throws Exception {
        final var diagnostic = DaoImpl.class.getDeclaredMethod("describeKryoUnavailability");
        diagnostic.setAccessible(true);
        Class.forName(DaoImpl.class.getName(), true, DaoImpl.class.getClassLoader());

        try (var parsers = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
            parsers.when(ParserFactory::createKryoParser).thenThrow(new ExceptionInInitializerError("NoClassDefFoundError: com.esotericsoftware.kryo.Kryo"));
            final String dotKryo = (String) diagnostic.invoke(null);
            assertTrue(dotKryo.contains("Kryo is absent from the classpath"), dotKryo);

            parsers.when(ParserFactory::createKryoParser).thenThrow(new IllegalStateException(new NoClassDefFoundError("com/esotericsoftware/kryo/Kryo")));
            final String slashKryo = (String) diagnostic.invoke(null);
            assertTrue(slashKryo.contains("Kryo is absent from the classpath"), slashKryo);

            parsers.when(ParserFactory::createKryoParser).thenThrow(new IllegalStateException(new ClassNotFoundException("com.esotericsoftware.kryo.Kryo")));
            final String cnfKryo = (String) diagnostic.invoke(null);
            assertTrue(cnfKryo.contains("Kryo is absent from the classpath"), cnfKryo);

            parsers.when(ParserFactory::createKryoParser).thenThrow(new ExceptionInInitializerError());
            final String emptyEii = (String) diagnostic.invoke(null);
            assertTrue(emptyEii.contains("parser failed to initialize"), emptyEii);

            parsers.when(ParserFactory::createKryoParser)
                    .thenThrow(new IllegalStateException(new NoClassDefFoundError("Could not initialize class com.esotericsoftware.kryo.Kryo")));
            final String couldNotInit = (String) diagnostic.invoke(null);
            assertTrue(couldNotInit.contains("parser failed to initialize"), couldNotInit);

            parsers.when(ParserFactory::createKryoParser).thenThrow(new SecurityException("denied"));
            final String security = (String) diagnostic.invoke(null);
            assertTrue(security.contains("loading it was denied"), security);

            parsers.when(ParserFactory::createKryoParser).thenReturn(null);
            final String recovered = (String) diagnostic.invoke(null);
            assertTrue(recovered.contains("parser can be created now"), recovered);
        }
    }
}

// Use a top-level class so Kryo can inspect it without resolving an enclosing class from a different loader.
final class KryoProbeContainer {
    Object value;
}

// The serializer supports application subclasses of immutable wrappers.
final class KryoHiddenContainer extends ImmutableCollection<Object> {
    KryoHiddenContainer() {
        super(List.of());
    }
}
