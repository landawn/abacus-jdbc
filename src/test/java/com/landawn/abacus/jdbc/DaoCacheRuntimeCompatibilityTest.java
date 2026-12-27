package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.parser.ParserFactory;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.EnumType;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.u;

@Tag("2025")
class DaoCacheRuntimeCompatibilityTest {
    @TempDir
    Path directory;

    @Tag("integration")
    @Test
    void disabledUnsafePreservesOtherCacheModesAndHasAClearAdapterFailure() throws Exception {
        runProbe("noUnsafe", System.getProperty("java.class.path"));
    }

    @Tag("integration")
    @Test
    void deniedUnsafeMemoryAccessHasACachedActionableFailure() throws Exception {
        runProbe("deniedUnsafeAdapter", System.getProperty("java.class.path"));
    }

    @Tag("integration")
    @Test
    void deniedUnsafeMemoryAccessExplainsUnavailableParserAndPreservesOtherModes() throws Exception {
        runProbe("deniedUnsafe", System.getProperty("java.class.path"));
    }

    @Tag("integration")
    @Test
    void deniedMemoryAccessWithKryoUnsafeDisabledPreservesOrdinaryCopies() throws Exception {
        runProbe("deniedUnsafeDisabled", System.getProperty("java.class.path"));
    }

    @Tag("integration")
    @Test
    void optionalKryoDoesNotPreventDaoCreationOrOtherCacheModes() throws Exception {
        final String classpath = Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator)))
                .filter(entry -> !Path.of(entry).getFileName().toString().matches("kryo-[^/]+\\.jar"))
                .collect(Collectors.joining(File.pathSeparator));
        runProbe("noKryo", classpath);
    }

    @Tag("integration")
    @Test
    void missingKryoDependencyIsNamedByTheDiagnostic() throws Exception {
        final String classpath = Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator)))
                .filter(entry -> !Path.of(entry).getFileName().toString().matches("minlog-[^/]+\\.jar"))
                .collect(Collectors.joining(File.pathSeparator));
        runProbe("noMinlog", classpath);
    }

    @Test
    void classLoaderDenyingKryoDoesNotPreventDaoClassInitialization() throws Exception {
        // ParserFactory swallows the denial; the DAO's own diagnostic probe must not fail harder than that, or every
        // DAO creation (including JSON/NONE users) would die with ExceptionInInitializerError.
        try (URLClassLoader loader = new URLClassLoader(classpathUrls(), ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("com.esotericsoftware.kryo.")) {
                    throw new SecurityException("package denied: " + name);
                }
                return super.loadClass(name, resolve);
            }
        }) {
            final Class<?> daoImpl = Class.forName("com.landawn.abacus.jdbc.DaoImpl", true, loader);
            assertSame(loader, daoImpl.getClassLoader());
            final Field reason = Class.forName("com.landawn.abacus.jdbc.DaoImpl$KryoUnavailability", true, loader).getDeclaredField("REASON");
            reason.setAccessible(true);
            final String message = (String) reason.get(null);
            assertTrue(message.contains("loading it was denied"), message);
            assertTrue(message.contains("package denied: com.esotericsoftware.kryo."), message);
            assertFalse(message.contains("absent from the classpath"), message);
        }
    }

    @ParameterizedTest(name = "Kryo visible through the parent = {0}")
    @ValueSource(booleans = { false, true })
    void missingUnsafeHelper_doesNotDisableOrdinaryCopies(final boolean sharedKryo) throws Exception {
        final ClassLoader application = getClass().getClassLoader();
        try (URLClassLoader loader = new URLClassLoader(classpathUrls(), ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                if (name.equals("com.esotericsoftware.kryo.unsafe.UnsafeUtil")) {
                    throw new ClassNotFoundException(name);
                }
                // A shared Kryo may see its internal helper even when the application cannot.
                if (sharedKryo && name.startsWith("com.esotericsoftware.")) {
                    return application.loadClass(name);
                }
                return super.loadClass(name, resolve);
            }
        }) {
            final Class<?> probe = Class.forName(Probe.class.getName(), true, loader);
            final String diagnostic = (String) probe.getMethod("verifyAdapterWithoutUnsafe").invoke(null);
            if (sharedKryo && com.esotericsoftware.kryo.util.Util.unsafe) {
                assertTrue(diagnostic.contains("unavailable under the current JVM or dependency settings"), diagnostic);
            } else if ("false".equals(System.getProperty("kryo.unsafe"))) {
                assertTrue(diagnostic.contains("-Dkryo.unsafe=false"), diagnostic);
            } else {
                assertTrue(diagnostic.contains("Kryo reports Unsafe unavailable"), diagnostic);
            }
        }
    }

    @Test
    void kryoDiagnostic_distinguishesALinkageFailureFromAnInitializationFailure() throws Exception {
        final var diagnostic = DaoImpl.class.getDeclaredMethod("describeKryoUnavailability");
        diagnostic.setAccessible(true);
        final RuntimeException unreadable = new IllegalStateException() {
            @Override
            public String toString() {
                throw new IllegalStateException("diagnostic unavailable");
            }
        };
        // The first reflective call can initialize DaoImpl. Its shared JSON parser must still come from the real factory.
        try (var parsers = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
            parsers.when(ParserFactory::createKryoParser)
                    .thenThrow(new IllegalStateException(new NoClassDefFoundError("com/esotericsoftware/kryo/io/Input")))
                    .thenThrow(new NoClassDefFoundError("Could not initialize class com.esotericsoftware.kryo.Kryo"))
                    .thenThrow(new ExceptionInInitializerError("module access denied"))
                    .thenThrow(unreadable)
                    .thenCallRealMethod();

            assertTrue(diagnostic.invoke(null).toString().contains("Kryo is absent from the classpath"));
            assertTrue(diagnostic.invoke(null).toString().contains("parser failed to initialize"));
            assertTrue(diagnostic.invoke(null).toString().contains("module access denied"));
            assertTrue(diagnostic.invoke(null).toString().contains("cause could not be determined"));
            assertTrue(diagnostic.invoke(null).toString().contains("parser can be created now"));
        }
    }

    private static URL[] classpathUrls() throws Exception {
        final List<URL> urls = new ArrayList<>();
        for (final String entry : System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator))) {
            urls.add(Path.of(entry).toUri().toURL());
        }
        return urls.toArray(new URL[0]);
    }

    private void runProbe(final String mode, final String classpath) throws Exception {
        final Path output = directory.resolve(mode + ".log");
        final String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        final List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", executable).toString());
        // Bound heap and CPU-sized worker pools so these small probes fit alongside the suite JVM.
        command.addAll(List.of("-Xms16m", "-Xmx256m", "-XX:+UseSerialGC", "-XX:ActiveProcessorCount=2"));
        // Keep the existing test runtime's module access so disabling Unsafe actually reaches DAO copying,
        // instead of letting an unrelated parser-initialization failure bypass the ordinary-copy assertions.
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
        if (mode.startsWith("deniedUnsafe")) {
            command.add("--sun-misc-unsafe-memory-access=deny");
        }
        if (!mode.startsWith("deniedUnsafe") || mode.equals("deniedUnsafeDisabled")) {
            command.add("-Dkryo.unsafe=false");
        }
        command.addAll(List.of("-cp", classpath, Probe.class.getName(), mode));
        final Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(process.waitFor(120, TimeUnit.SECONDS), () -> "Cache compatibility probe " + mode + " did not finish\n" + readOutput(output));
            if (mode.startsWith("deniedUnsafe")) {
                assumeFalse(readOutput(output).contains("Unrecognized option: --sun-misc-unsafe-memory-access"),
                        "This JVM does not support the Unsafe memory-access policy option");
            }
            assertEquals(0, process.exitValue(), () -> readOutput(output));
            assertTrue(readOutput(output).contains("CACHE COMPATIBILITY PASSED"), () -> readOutput(output));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static String readOutput(final Path output) {
        try {
            return Files.readString(output);
        } catch (final java.io.IOException e) {
            return e.toString();
        }
    }

    public static final class Probe {
        public enum Code {
            FIRST, SECOND
        }

        public enum ConstantBody {
            FIRST {
                @Override
                public String toString() {
                    throw new AssertionError("A cache key must not render an enum via toString()");
                }
            }
        }

        public record Bindings(Code byName, @Type(enumerated = EnumType.ORDINAL) Code byOrdinal) {
        }

        public static final class Value {
            @Id
            private long id;
            private String name;

            public Value() {
            }

            public long getId() {
                return id;
            }

            public void setId(final long id) {
                this.id = id;
            }

            public String getName() {
                return name;
            }

            public void setName(final String name) {
                this.name = name;
            }
        }

        private static void checkMissingLibrary(final String reason) {
            // A fresh JVM would have to attach a mocking agent just to verify that no JDBC method runs.
            final AtomicInteger calls = new AtomicInteger();
            final DataSource source = (DataSource) Proxy.newProxyInstance(Probe.class.getClassLoader(), new Class<?>[] { DataSource.class },
                    (proxy, method, args) -> {
                        calls.incrementAndGet();
                        throw new AssertionError("Unexpected data source call: " + method);
                    });
            final ProbeDao dao = JdbcUtil.createDao(ProbeDao.class, source);
            assertEquals("immutable", dao.getLabel());
            final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, dao::getBean);
            assertTrue(failure.getMessage().contains(reason), failure::getMessage);
            assertTrue(failure.getMessage().contains("CacheSerialization.JSON"), failure::getMessage);
            assertEquals("original", dao.getJson().get(0).getName());
            assertEquals(0, calls.get());
        }

        public interface ProbeDao extends NonUpdateCrudDao<Value, Long, ProbeDao> {
            @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
            default String getLabel() {
                return "immutable";
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
            default Value getBean() {
                return value();
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
            default List<Value> getList() {
                return new ArrayList<>(List.of(value()));
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
            default ImmutableList<Value> getImmutable() {
                return ImmutableList.of(value());
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ImmutableList<Value> getJson() {
                return ImmutableList.of(value());
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.NONE)
            default String getArgumentType(final Object argument) {
                return argument.getClass().getName();
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.NONE)
            default boolean getArgumentPresence(final u.Nullable<?> argument) {
                return argument.isPresent();
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.NONE)
            default ImmutableList<Value> getNone() {
                return ImmutableList.of(value());
            }
        }

        private static Value value() {
            final Value value = new Value();
            value.id = 1;
            value.name = "original";
            return value;
        }

        public static void main(final String[] args) throws Exception {
            if (args[0].equals("deniedUnsafeAdapter")) {
                DeniedUnsafeAdapterProbe.verify();
                System.out.println("CACHE COMPATIBILITY PASSED: " + args[0]);
                return;
            }
            final boolean noKryo = args[0].equals("noKryo");
            final boolean noMinlog = args[0].equals("noMinlog");
            final boolean deniedUnsafe = args[0].equals("deniedUnsafe");
            if (noKryo) {
                assertThrows(ClassNotFoundException.class, () -> Class.forName("com.esotericsoftware.kryo.Kryo"));
            } else if (noMinlog) {
                // Kryo's entry class is present and loadable; only its transitive logging dependency is gone.
                Class.forName("com.esotericsoftware.kryo.Kryo", false, Probe.class.getClassLoader());
                assertThrows(ClassNotFoundException.class, () -> Class.forName("com.esotericsoftware.minlog.Log"));
                assertFalse(com.landawn.abacus.parser.ParserFactory.isKryoParserAvailable());
            } else if (!deniedUnsafe) {
                assertFalse(com.esotericsoftware.kryo.util.Util.unsafe);
            }
            Class.forName("com.landawn.abacus.jdbc.DaoImpl");
            // Creating the DAO starts background cache eviction. Keep the dependency checks in this
            // process so no task outlives a short-lived URLClassLoader in the main test JVM.
            if (noKryo || noMinlog) {
                checkMissingLibrary(noKryo ? "absent from the classpath" : "one of its dependencies is missing");
            }

            try (com.zaxxer.hikari.HikariDataSource dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil
                    .createHikariDataSource("jdbc:h2:mem:cache_compatibility", "sa", "")) {
                final ProbeDao dao = JdbcUtil.createDao(ProbeDao.class, dataSource);
                final ImmutableList<Value> json = dao.getJson();
                json.get(0).name = "changed";
                assertEquals("original", dao.getJson().get(0).name);
                assertSame(dao.getNone(), dao.getNone());
                final boolean kryoAvailable = !noKryo && com.landawn.abacus.parser.ParserFactory.isKryoParserAvailable();
                if (!deniedUnsafe) {
                    assertEquals(!noKryo && !noMinlog, kryoAvailable, "Existing module access must keep the disabled-Unsafe public DAO path available");
                }
                if (kryoAvailable) {
                    final Value first = dao.getBean();
                    first.name = "changed";
                    assertEquals("original", dao.getBean().name);
                    final List<Value> list = dao.getList();
                    list.get(0).name = "changed";
                    assertEquals("original", dao.getList().get(0).name);
                    assertNotSame(list, dao.getList());
                }
                final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, dao::getImmutable);
                assertTrue(failure.getMessage().contains(kryoAvailable ? "requires sun.misc.Unsafe" : "Kryo is not available"));
                if (noKryo) {
                    // The diagnostic must name the missing dependency, not blame runtime settings.
                    assertTrue(failure.getMessage().contains("absent from the classpath"), failure::getMessage);
                    assertFalse(failure.getMessage().contains("failed to initialize"), failure::getMessage);
                }
                if (noMinlog) {
                    // Kryo's entry class loads, so the diagnostic must quote the missing transitive class rather
                    // than guess at JVM access settings or claim Kryo itself is absent.
                    assertTrue(failure.getMessage().contains("one of its dependencies is missing"), failure::getMessage);
                    assertTrue(failure.getMessage().contains("minlog"), failure::getMessage);
                    assertFalse(failure.getMessage().contains("absent from the classpath"), failure::getMessage);
                    assertFalse(failure.getMessage().contains("JVM"), failure::getMessage);
                }
                if (deniedUnsafe) {
                    if (!kryoAvailable) {
                        // Kryo itself can fail during parser initialization under the JVM policy, before the
                        // DAO adapter runs. Its public diagnostic must explain this distinct availability case
                        // rather than suggesting the dependency is missing.
                        assertTrue(failure.getMessage().contains("on the classpath but its parser failed to initialize"), failure::getMessage);
                        assertTrue(failure.getMessage().contains("JVM"), failure::getMessage);
                        assertFalse(failure.getMessage().contains("absent from the classpath"), failure::getMessage);
                        assertThrows(UnsupportedOperationException.class, dao::getBean);
                    }
                } else if (!noKryo && !noMinlog) {
                    assertTrue(failure.getMessage().contains("-Dkryo.unsafe=false"), failure::getMessage);
                    verifyAdapterWithoutUnsafe();
                }
                assertEquals("original", dao.getJson().get(0).name);
                assertSame(dao.getNone(), dao.getNone());
                if (noKryo) {
                    verifyJsonCacheKeyFallback();
                    verifyArgumentTypes(dao);
                    verifyChildLoaderEnums();
                    DaoCacheKeyAndFilterTest.verifyBindingKeys(false);
                    DaoCacheJsonSerializationTest.verifyNoKryoThreadScope();
                }
                System.out.println("CACHE COMPATIBILITY PASSED: " + args[0]);
            }
        }

        @com.landawn.abacus.annotation.AccessFieldByMethod
        public static final class UnprintableArgument {
            private String name;

            public String getName() {
                throw new IllegalStateException("argument unavailable");
            }

            public void setName(final String name) {
                this.name = name;
            }
        }

        private static void verifyArgumentTypes(final ProbeDao dao) {
            // JSON writes both numbers as 2. Distinguish them even when nested or used as map keys.
            assertEquals(Integer.class.getName(), dao.getArgumentType(2));
            assertEquals(Long.class.getName(), dao.getArgumentType(2L));
            assertEquals(Integer.class.getName(), dao.getArgumentType(2));
            assertFalse(dao.getArgumentPresence(u.Nullable.empty()));
            assertTrue(dao.getArgumentPresence(u.Nullable.of(null)));
            assertFalse(dao.getArgumentPresence(u.Nullable.empty()));

            // Each of these wrappers renders as JSON null. The position and presence of each
            // nested value matter even when every enclosing wrapper has the same Java type.
            assertNotEquals(jsonKey(u.Nullable.empty()), jsonKey(u.Nullable.of(null)));
            assertNotEquals(jsonKey(u.Optional.empty()), jsonKey(u.Optional.of(u.Optional.empty())));
            assertNotEquals(jsonKey(java.util.Optional.empty()), jsonKey(java.util.Optional.of(java.util.Optional.empty())));
            assertNotEquals(jsonKey(List.of(u.Nullable.empty(), u.Nullable.of(u.Nullable.empty()))),
                    jsonKey(List.of(u.Nullable.of(u.Nullable.empty()), u.Nullable.empty())));
            assertNotEquals(jsonKey(Map.of(1, "v")), jsonKey(Map.of("1", "v")));
            assertNotEquals(jsonKey(java.util.Collections.singletonMap(null, "v")), jsonKey(java.util.Collections.singletonMap("null", "v")));
            assertNotEquals(jsonKey(List.of(1, 2L, 3L)), jsonKey(List.of(1, 2, 3L)));
            assertNotEquals(jsonKey(List.of(1, 2)), jsonKey(new Integer[] { 1, 2 }));
            assertNotEquals(jsonKey(new Integer[0]), jsonKey(new Long[0]));
            assertNotEquals(jsonKey('x'), jsonKey("x"));
            final Object typed = DaoUtil.TypedParameter.of(1L, ParserUtil.getBeanInfo(Value.class).getPropInfo("id"));
            assertTrue(typed instanceof DaoUtil.TypedParameter);
            assertNotEquals(jsonKey(u.Optional.of(typed)), jsonKey(u.Optional.of(u.Optional.of(typed))));
            assertNotEquals(jsonKey(u.Nullable.of(typed)), jsonKey(u.Nullable.of(u.Nullable.of(typed))));
            assertNotEquals(jsonKey(List.of(java.util.Optional.of(typed))), jsonKey(List.of(java.util.Optional.of(java.util.Optional.of(typed)))));
            assertNotEquals(jsonKey(Filters.eq("id", u.Optional.of(typed))), jsonKey(Filters.eq("id", u.Optional.of(u.Optional.of(typed)))));
            for (final Object time : List.of(java.time.Period.ofDays(2), java.time.YearMonth.of(2026, 1), java.time.OffsetTime.parse("12:34:56.123456789Z"),
                    java.time.ZoneId.of("Europe/Paris"))) {
                assertEquals(jsonKey(time), jsonKey(time));
                assertNotEquals(jsonKey(time), jsonKey(time.toString()));
            }
            assertNotEquals(jsonKey(Filters.eq("id", 1)), jsonKey(Filters.eq("id", 1L)));
            assertEquals(jsonKey(Map.of("id", List.of(1L, 2L))), jsonKey(Map.of("id", List.of(1L, 2L))));
        }

        private static void verifyChildLoaderEnums() throws Exception {
            final URL classes = Probe.class.getProtectionDomain().getCodeSource().getLocation();
            try (URLClassLoader child = new URLClassLoader(new URL[] { classes }, ClassLoader.getPlatformClassLoader())) {
                for (final Enum<?> original : List.of(Code.FIRST, ConstantBody.FIRST)) {
                    final Object copy = child.loadClass(original.getDeclaringClass().getName()).getEnumConstants()[0];
                    assertNotSame(original.getClass(), copy.getClass());
                    assertNotEquals(jsonKey(original), jsonKey(copy));
                    assertEquals(jsonKey(copy), jsonKey(copy));
                    // A name visible in both loaders can resolve successfully and still retain the child.
                    final Field types = com.landawn.abacus.type.TypeFactory.class.getDeclaredField("javaType2TypeCache");
                    types.setAccessible(true);
                    assertFalse(((Map<?, ?>) types.get(null)).containsKey(copy.getClass()));
                }
            }
        }

        private static String jsonKey(final Object argument) {
            final String key = JdbcUtil.createCacheKey("events", "EventDao.get", "1", new Object[] { argument }, JdbcUtil.logger);
            assertNotNull(key);
            return key;
        }

        private static void verifyJsonCacheKeyFallback() {
            // Both IN predicates render identically, yet one binds names and the other binds ordinals.
            final var properties = ParserUtil.getBeanInfo(Bindings.class);
            final var byName = properties.getPropInfo("byName");
            final var byOrdinal = properties.getPropInfo("byOrdinal");
            final Object[] names = {
                    Filters.in("code", List.of(DaoUtil.TypedParameter.of(Code.FIRST, byName), DaoUtil.TypedParameter.of(Code.SECOND, byName))) };
            final Object[] ordinals = {
                    Filters.in("code", List.of(DaoUtil.TypedParameter.of(Code.FIRST, byOrdinal), DaoUtil.TypedParameter.of(Code.SECOND, byOrdinal))) };
            assertEquals(names[0].toString(), ordinals[0].toString());
            final String nameKey = JdbcUtil.createCacheKey("events", "EventDao.list", "1", names, JdbcUtil.logger);
            final String ordinalKey = JdbcUtil.createCacheKey("events", "EventDao.list", "1", ordinals, JdbcUtil.logger);
            assertNotNull(nameKey);
            assertNotNull(ordinalKey);
            assertNotEquals(nameKey, ordinalKey);
            assertEquals(nameKey, JdbcUtil.createCacheKey("events", "EventDao.list", "1", names, JdbcUtil.logger));

            // A second iterator would reverse the prefix and suffix around the condition.
            final var criteria = Filters.eq("id", 1);
            assertNotEquals(jsonKey(orderedSet(List.of("common", criteria, "first"), true)), jsonKey(orderedSet(List.of("common", criteria, "second"), true)));
            assertNotEquals(jsonKey(alternatingMap("first")), jsonKey(alternatingMap("second")));
            // Integer and Long render identically. Record each value and its type on the same pass.
            assertNotEquals(jsonKey(orderedSet(List.of(1, criteria, 2L), true)), jsonKey(orderedSet(List.of(2, criteria, 1L), false)));

            // A container bound as one condition operand can change order between rendering and binding.
            for (final Object operand : List.of(orderedSet(List.of(1, 2L), true), alternatingMap("first"))) {
                final Object[] args = { Filters.and(Filters.eq("code", operand), criteria) };
                assertNull(JdbcUtil.createCacheKey("events", "EventDao.list", "1", args, JdbcUtil.logger));
            }

            // Discovering an anonymous argument's enclosing method can load Probe's optional Kryo signatures. Whether
            // that happens depends on how abacus-common classifies the class. Either way the call is only not cached.
            final Object anonymous = new Object() {
                @Override
                public String toString() {
                    throw new IllegalStateException("argument unavailable");
                }
            };
            FailingLogAppender.withLoggerFailingOn("Failed to generate cache key", new AtomicInteger(),
                    () -> assertNull(JdbcUtil.createCacheKey("events", "EventDao.get", "1", new Object[] { anonymous }, JdbcUtil.logger)));

            // A named bean whose getter fails exercises the JSON serialization failure path when Kryo is absent.
            final AtomicInteger warnings = new AtomicInteger();
            FailingLogAppender.withLoggerFailingOn("Failed to generate cache key", warnings,
                    () -> assertNull(JdbcUtil.createCacheKey("events", "EventDao.get", "1", new Object[] { new UnprintableArgument() }, JdbcUtil.logger)));
            assertEquals(1, warnings.get());
        }

        private static <T> Set<T> orderedSet(final List<T> elements, final boolean alternate) {
            return new AbstractSet<>() {
                private boolean reverse;

                @Override
                public Iterator<T> iterator() {
                    final List<T> order = reverse ? elements.reversed() : elements;
                    reverse = alternate && !reverse;
                    return order.iterator();
                }

                @Override
                public int size() {
                    return elements.size();
                }
            };
        }

        private static Map<String, Object> alternatingMap(final String value) {
            return new AbstractMap<>() {
                private final Set<Entry<String, Object>> entries = orderedSet(
                        List.of(Map.entry("common", "common"), Map.entry("condition", Filters.eq("id", 1)), Map.entry("value", value)), true);

                @Override
                public Set<Entry<String, Object>> entrySet() {
                    return entries;
                }
            };
        }

        public static String verifyAdapterWithoutUnsafe() throws Exception {
            // A plain Kryo instance independently checks the adapter's lazy boundary without relying on
            // ParserFactory's registrations or changing process-global static fields.
            final com.esotericsoftware.kryo.Kryo kryo = new com.esotericsoftware.kryo.Kryo();
            kryo.setRegistrationRequired(false);
            final java.lang.reflect.Constructor<?> wrapper = Class.forName("com.landawn.abacus.jdbc.DaoImpl$KryoCacheCopy")
                    .getDeclaredConstructor(Object.class);
            wrapper.setAccessible(true);
            final Value source = value();
            final Value copy = (Value) kryo.copy(wrapper.newInstance(source));
            assertNotSame(source, copy);
            source.name = "changed";
            assertEquals("original", copy.name);
            final List<?> copiedList = (List<?>) kryo.copy(wrapper.newInstance(new ArrayList<>(List.of(source))));
            assertNotSame(source, copiedList.get(0));
            final ImmutableList<Value> immutable = ImmutableList.of(source);
            final Object adapted = wrapper.newInstance(immutable);
            final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> kryo.copy(adapted));
            assertTrue(failure.getMessage().contains("requires sun.misc.Unsafe"));
            // The fallback installs a copy-only serializer. It cannot silently change the wire format.
            try (var input = new com.esotericsoftware.kryo.io.Input(new byte[0]);
                 var output = new com.esotericsoftware.kryo.io.Output(32)) {
                assertThrows(UnsupportedOperationException.class, () -> kryo.writeObject(output, immutable));
                assertThrows(UnsupportedOperationException.class, () -> kryo.readObject(input, immutable.getClass()));
                assertEquals(0, input.position());
                assertEquals(0, output.position());
            }
            return failure.getMessage();
        }
    }

    // Keep the custom Serializer's verification linkage outside the entry point used without Kryo.
    private static final class DeniedUnsafeAdapterProbe {
        private static void verify() throws Exception {
            final com.esotericsoftware.kryo.Kryo kryo = new com.esotericsoftware.kryo.Kryo();
            kryo.setRegistrationRequired(false);
            final java.lang.reflect.Constructor<?> envelope = Class.forName("com.landawn.abacus.jdbc.DaoImpl$KryoCacheCopy")
                    .getDeclaredConstructor(Object.class);
            envelope.setAccessible(true);
            final ArrayList<String> ordinary = new ArrayList<>(List.of("ordinary"));
            assertEquals(ordinary, kryo.copy(envelope.newInstance(ordinary)));
            final ImmutableList<String> source = ImmutableList.of("immutable");
            final Object adapted = envelope.newInstance(source);
            final UnsupportedOperationException first = assertThrows(UnsupportedOperationException.class, () -> kryo.copy(adapted));
            assertTrue(first.getMessage().contains("--sun-misc-unsafe-memory-access=deny"), first::getMessage);
            assertTrue(first.getMessage().contains("application serializer"), first::getMessage);
            assertTrue(first.getCause() instanceof UnsupportedOperationException);
            assertTrue(String.valueOf(first.getCause().getMessage()).contains("objectFieldOffset"), () -> first.getCause().toString());
            final UnsupportedOperationException retry = assertThrows(UnsupportedOperationException.class, () -> kryo.copy(adapted));
            assertNotSame(first, retry);
            assertSame(first.getCause(), retry.getCause());
            final Object ordinaryCopy = kryo.copy(envelope.newInstance(ordinary));
            assertEquals(ordinary, ordinaryCopy);
            assertNotSame(ordinary, ordinaryCopy);

            // An application's copy policy remains authoritative even after the built-in adapter has cached
            // an unavailable capability. Registering this instance affects only this isolated Kryo graph.
            kryo.register(source.getClass(), new com.esotericsoftware.kryo.Serializer<>() {
                @Override
                public Object copy(final com.esotericsoftware.kryo.Kryo ignored, final Object original) {
                    return original;
                }

                @Override
                public void write(final com.esotericsoftware.kryo.Kryo ignored, final com.esotericsoftware.kryo.io.Output output, final Object object) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Object read(final com.esotericsoftware.kryo.Kryo ignored, final com.esotericsoftware.kryo.io.Input input, final Class<?> type) {
                    throw new UnsupportedOperationException();
                }
            });
            assertSame(source, kryo.copy(envelope.newInstance(source)));
        }
    }
}
