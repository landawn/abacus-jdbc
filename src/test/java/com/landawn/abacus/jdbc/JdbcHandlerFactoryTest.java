package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.jdbc.Jdbc.Handler;
import com.landawn.abacus.jdbc.Jdbc.HandlerFactory;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple3;

class JdbcHandlerFactoryTest extends JdbcTestSupport {

    @TempDir
    Path tempDir;

    @AfterEach
    void clearSpringContext() {
        new SpringApplicationContext().setApplicationContext(null);
    }

    // Handler default methods & factory creation

    @Test
    public void testHandlerDefaultMethods() {
        Jdbc.Handler<Object> handler = new Jdbc.Handler<>() {
        };

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        handler.beforeInvoke(new Object(), new Object[0], methodSignature);
        handler.afterInvoke("result", new Object(), new Object[0], methodSignature);

        assertTrue(handler instanceof Jdbc.Handler);
        assertSame(method, methodSignature._1);
        assertEquals(0, paramTypes.size());
        assertEquals(Object.class, methodSignature._3);
    }

    @Test
    public void testHandlerFactoryCreateWithBoth() {
        List<String> calls = new ArrayList<>();

        Jdbc.Handler<Object> handler = Jdbc.HandlerFactory.create((target, args, methodSig) -> calls.add("before"),
                (result, target, args, methodSig) -> calls.add("after"));

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        handler.beforeInvoke(new Object(), new Object[0], methodSignature);
        handler.afterInvoke("result", new Object(), new Object[0], methodSignature);

        assertEquals(2, calls.size());
        assertEquals("before", calls.get(0));
        assertEquals("after", calls.get(1));
    }

    @Test
    public void testHandlerFactoryCreateWithNullSignature() {
        final boolean[] beforeCalled = { false };
        final boolean[] afterCalled = { false };
        final Jdbc.Handler<Object> handler = Jdbc.HandlerFactory.create(
                (Throwables.TriConsumer<Object, Object[], Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, RuntimeException>) (proxy, args,
                        sig) -> beforeCalled[0] = true,
                (Throwables.QuadConsumer<Object, Object, Object[], Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, RuntimeException>) (result, proxy, args,
                        sig) -> afterCalled[0] = true);

        handler.beforeInvoke(new Object(), new Object[0], null);
        handler.afterInvoke(null, new Object(), new Object[0], null);
        assertTrue(beforeCalled[0]);
        assertTrue(afterCalled[0]);
    }

    @Test
    public void testHandlerFactoryCreateWithBeforeInvoke() {
        List<String> calls = new ArrayList<>();

        Jdbc.Handler<Object> handler = Jdbc.HandlerFactory.createForBeforeInvoke((target, args, methodSig) -> calls.add("before"));

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        handler.beforeInvoke(new Object(), new Object[0], methodSignature);
        handler.beforeInvoke(new Object(), new Object[0], null);

        assertEquals(2, calls.size());
        assertEquals("before", calls.get(0));
        assertEquals("before", calls.get(1));
    }

    @Test
    public void testHandlerFactoryCreateWithAfterInvoke() {
        List<String> calls = new ArrayList<>();

        Jdbc.Handler<Object> handler = Jdbc.HandlerFactory.createForAfterInvoke(
                (Throwables.QuadConsumer<Object, Object, Object[], Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, RuntimeException>) (result, target, args,
                        methodSig) -> calls.add("after"));

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        handler.afterInvoke("result", new Object(), new Object[0], methodSignature);
        handler.afterInvoke(null, new Object(), new Object[0], null);

        assertEquals(2, calls.size());
        assertEquals("after", calls.get(0));
        assertEquals("after", calls.get(1));
    }

    @Test
    void factoryAcceptsSupertypeActionsForSpecificTargetType() {
        final AtomicInteger count = new AtomicInteger();
        final Throwables.TriConsumer<Object, Object[], Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, RuntimeException> before = (t, a, s) -> count
                .incrementAndGet();
        final Throwables.QuadConsumer<Object, Object, Object[], Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, RuntimeException> after = (r, t, a,
                s) -> count.incrementAndGet();
        final Handler<SampleDao> h1 = HandlerFactory.createForBeforeInvoke(before);
        final Handler<SampleDao> h2 = HandlerFactory.createForAfterInvoke(after);
        final Handler<SampleDao> h3 = HandlerFactory.create(before, after);
        h1.beforeInvoke(null, new Object[0], null);
        h2.afterInvoke(null, null, new Object[0], null);
        h3.beforeInvoke(null, new Object[0], null);
        h3.afterInvoke(null, null, new Object[0], null);
        assertEquals(4, count.get());
    }

    // Registration, unregistration, and lookup

    @Test
    public void testHandlerFactoryRegisterByClass() {
        try {
            assertTrue(Jdbc.HandlerFactory.register(RegisterByClassHandler.class));
            Jdbc.Handler<?> retrieved = Jdbc.HandlerFactory.get(RegisterByClassHandler.class);
            assertNotNull(retrieved);
            assertTrue(retrieved instanceof RegisterByClassHandler);

            assertFalse(Jdbc.HandlerFactory.register(RegisterByClassHandler.class));
        } finally {
            Jdbc.HandlerFactory.unregister(RegisterByClassHandler.class);
        }
    }

    @Test
    public void testHandlerFactoryRegisterInstance() {
        Jdbc.Handler<Object> handler = new Jdbc.Handler<>() {
        };

        boolean registered = Jdbc.HandlerFactory.register(handler);
        assertTrue(registered);
    }

    @Test
    public void testHandlerFactoryRegisterAndGetWithQualifier() {
        final String qualifier = "TestHandlerUnique_" + System.nanoTime();
        final TestHandler handler = new TestHandler();
        try {
            assertTrue(Jdbc.HandlerFactory.register(qualifier, handler));
            assertFalse(Jdbc.HandlerFactory.register(qualifier, handler));
            assertSame(handler, Jdbc.HandlerFactory.get(qualifier));
        } finally {
            Jdbc.HandlerFactory.unregister(qualifier);
        }
    }

    @Test
    public void testHandlerFactoryGetNotFoundReturnsNull() {
        assertNull(Jdbc.HandlerFactory.get("nonExistentHandler_xyz_12345"));
        assertNull(Jdbc.HandlerFactory.get((Class<? extends Jdbc.Handler<?>>) (Class<?>) java.io.Serializable.class));
    }

    @Test
    public void testHandlerFactoryPropagatesConstructorFailure() {
        assertSame(FailingConstructorHandler.FAILURE,
                assertThrows(IllegalStateException.class, () -> Jdbc.HandlerFactory.register(FailingConstructorHandler.class)));
        assertSame(FailingConstructorHandler.FAILURE,
                assertThrows(IllegalStateException.class, () -> Jdbc.HandlerFactory.getOrCreate(FailingConstructorHandler.class)));
        assertNull(Jdbc.HandlerFactory.get(FailingConstructorHandler.class));
    }

    @Test
    public void testHandlerFactoryGetOrCreate() {
        try {
            Jdbc.Handler<?> handler = Jdbc.HandlerFactory.getOrCreate(GetOrCreateHandler.class);
            assertNotNull(handler);

            Jdbc.Handler<?> handler2 = Jdbc.HandlerFactory.getOrCreate(GetOrCreateHandler.class);
            assertSame(handler, handler2);
        } finally {
            Jdbc.HandlerFactory.unregister(GetOrCreateHandler.class);
        }
    }

    @Tag("2025")
    @Test
    public void testHandlerFactoryGetOrCreateReturnsPreRegisteredInstance() {
        Jdbc.Handler<Object> winner = new Jdbc.Handler<>() {
        };

        Jdbc.HandlerFactory.register(winner);

        @SuppressWarnings({ "unchecked", "rawtypes" })
        Class<? extends Jdbc.Handler<?>> handlerClass = (Class) winner.getClass();
        Jdbc.Handler<?> retrieved = Jdbc.HandlerFactory.getOrCreate(handlerClass);

        assertSame(winner, retrieved, "getOrCreate must return the registered winner, not a fresh instance");
    }

    @Test
    void getOrCreateUsesRegistrationMadeDuringConstruction() {
        try {
            assertSame(RegisteringHandler.WINNER, Jdbc.HandlerFactory.getOrCreate(RegisteringHandler.class));
            assertSame(RegisteringHandler.WINNER, Jdbc.HandlerFactory.get(RegisteringHandler.class));
        } finally {
            Jdbc.HandlerFactory.unregister(RegisteringHandler.class);
        }
    }

    @Test
    void registerByClassReturnsFalseWhenConstructorRegistersItself() {
        try {
            assertFalse(Jdbc.HandlerFactory.register(RegisteringHandler.class));
            assertSame(RegisteringHandler.WINNER, Jdbc.HandlerFactory.get(RegisteringHandler.class));
        } finally {
            Jdbc.HandlerFactory.unregister(RegisteringHandler.class);
        }
    }

    @Test
    void missingConstructorLeavesTheQualifierFreeForExplicitRegistration() {
        assertThrows(IllegalArgumentException.class, () -> Jdbc.HandlerFactory.getOrCreate(ExplicitHandler.class));
        assertNull(Jdbc.HandlerFactory.get(ExplicitHandler.class));
        final ExplicitHandler supplied = new ExplicitHandler(1);
        try {
            assertTrue(Jdbc.HandlerFactory.register(supplied));
            assertFalse(Jdbc.HandlerFactory.register(ExplicitHandler.class), "A duplicate registration must not try the missing constructor");
            assertSame(supplied, Jdbc.HandlerFactory.getOrCreate(ExplicitHandler.class));
        } finally {
            Jdbc.HandlerFactory.unregister(ExplicitHandler.class);
        }
    }

    @Test
    void returnsTheWinnerEvenIfItIsUnregisteredBeforeASecondLookup() {
        final ContendedHandler winner = new ContendedHandler();
        try (MockedStatic<Jdbc.HandlerFactory> registry = mockStatic(Jdbc.HandlerFactory.class, CALLS_REAL_METHODS)) {
            registry.when(() -> Jdbc.HandlerFactory.get(ContendedHandler.class)).thenAnswer(invocation -> {
                assertTrue(Jdbc.HandlerFactory.register(winner));
                return null;
            }).thenAnswer(invocation -> {
                Jdbc.HandlerFactory.unregister(ContendedHandler.class);
                return invocation.callRealMethod();
            });

            assertSame(winner, Jdbc.HandlerFactory.getOrCreate(ContendedHandler.class));
        } finally {
            Jdbc.HandlerFactory.unregister(ContendedHandler.class);
        }
    }

    @Test
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void unregisterCreateWidenedExceptionsAndInterruptRestoration() {
        final String qualifier = getClass().getName() + ".unreg." + System.nanoTime();
        final Handler<Object> custom = new Handler<>() {
        };

        assertTrue(HandlerFactory.register(qualifier, custom));
        assertSame(custom, HandlerFactory.get(qualifier));
        assertTrue(HandlerFactory.unregister(qualifier));
        assertFalse(HandlerFactory.unregister(qualifier));
        assertNull(HandlerFactory.get(qualifier));

        assertTrue(HandlerFactory.register(UnregisterableHandler.class));
        assertTrue(HandlerFactory.get(UnregisterableHandler.class) instanceof UnregisterableHandler);
        assertTrue(HandlerFactory.unregister(UnregisterableHandler.class));
        assertFalse(HandlerFactory.unregister(UnregisterableHandler.class));
        assertNull(HandlerFactory.get(UnregisterableHandler.class));

        assertThrows(IllegalArgumentException.class, () -> HandlerFactory.unregister((String) null));
        assertThrows(IllegalArgumentException.class, () -> HandlerFactory.unregister(""));
        assertThrows(IllegalArgumentException.class, () -> HandlerFactory.unregister((Class<? extends Handler<?>>) null));

        // Built-in EMPTY registrations cannot be removed.
        final String emptyInterfaceKey = ClassUtil.getCanonicalClassName(Handler.class);
        final String emptyImplKey = ClassUtil.getClassName(HandlerFactory.EMPTY.getClass());
        assertFalse(HandlerFactory.unregister(emptyInterfaceKey));
        assertFalse(HandlerFactory.unregister(emptyImplKey));
        assertFalse(HandlerFactory.unregister((Class) Handler.class));
        assertSame(HandlerFactory.EMPTY, HandlerFactory.get(emptyInterfaceKey));
        assertSame(HandlerFactory.EMPTY, HandlerFactory.get(emptyImplKey));

        // HandlerFactory.create accepts actions with distinct RuntimeException subclasses.
        final Throwables.TriConsumer<Object, Object[], Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, IllegalStateException> before = (p, a, s) -> {
            throw new IllegalStateException("before");
        };
        final Throwables.QuadConsumer<Object, Object, Object[], Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, IllegalArgumentException> after = (r, p, a,
                s) -> {
            throw new IllegalArgumentException("after");
        };
        final Handler<Object> combined = HandlerFactory.create(before, after);
        assertThrows(IllegalStateException.class, () -> combined.beforeInvoke(new Object(), new Object[0], null));
        assertThrows(IllegalArgumentException.class, () -> combined.afterInvoke(null, new Object(), new Object[0], null));

        // Interrupt status is restored when optional Spring bean lookup throws an interruption.
        final ApplicationContext ctx = mock(ApplicationContext.class);
        final String interruptedQualifier = getClass().getName() + ".interrupted." + System.nanoTime();
        when(ctx.getBean(interruptedQualifier)).thenThrow(new UncheckedInterruptedException(new InterruptedException("by-qualifier")));
        when(ctx.getBean(SpringInterruptedByClassHandler.class)).thenThrow(new UncheckedInterruptedException(new InterruptedException("by-class")));
        when(ctx.getBean(SpringInterruptedByQualifierHandler.class)).thenReturn(null);
        when(ctx.getBean(SpringInterruptedByQualifierHandler.class.getCanonicalName()))
                .thenThrow(new UncheckedInterruptedException(new InterruptedException("by-fallback-qualifier")));

        new SpringApplicationContext().setApplicationContext(ctx);
        try {
            assertNull(HandlerFactory.get(interruptedQualifier));
            assertTrue(Thread.interrupted(), "HandlerFactory.get(String) should restore interrupt flag");

            assertNull(HandlerFactory.get(SpringInterruptedByClassHandler.class));
            assertTrue(Thread.interrupted(), "HandlerFactory.get(Class) should restore interrupt flag from class lookup");

            assertNull(HandlerFactory.get(SpringInterruptedByQualifierHandler.class));
            assertTrue(Thread.interrupted(), "HandlerFactory.get(Class) should restore interrupt flag from qualifier fallback");
        } finally {
            Thread.interrupted();
            new SpringApplicationContext().setApplicationContext(null);
        }
    }

    // Optional Spring integration, named-bean fallback, and lifecycle tests

    @Test
    public void testHandlerFactoryGetByQualifierReturnsConcurrentRegistrationWinner() {
        final String qualifier = getClass().getName() + ".qualifierRace." + System.nanoTime();
        final Jdbc.Handler<Object> winner = new Jdbc.Handler<>() {
        };
        final Jdbc.Handler<Object> springBean = new Jdbc.Handler<>() {
        };
        final ApplicationContext applicationContext = mock(ApplicationContext.class);

        when(applicationContext.getBean(qualifier)).thenAnswer(invocation -> {
            assertTrue(Jdbc.HandlerFactory.register(qualifier, winner));
            return springBean;
        });

        new SpringApplicationContext().setApplicationContext(applicationContext);

        try {
            assertSame(winner, Jdbc.HandlerFactory.get(qualifier));
        } finally {
            Jdbc.HandlerFactory.unregister(qualifier);
            new SpringApplicationContext().setApplicationContext(null);
        }
    }

    @Test
    void getByClassFallsBackToNamedSpringHandlerAfterTypeLookupFails() {
        final ApplicationContext context = mock(ApplicationContext.class);
        final NamedSpringHandler bean = new NamedSpringHandler();
        final String qualifier = NamedSpringHandler.class.getCanonicalName();
        when(context.getBean(NamedSpringHandler.class)).thenThrow(new IllegalStateException("ambiguous type"));
        when(context.getBean(qualifier)).thenReturn(bean);
        final SpringApplicationContext registration = new SpringApplicationContext();
        registration.setApplicationContext(context);
        try {
            assertSame(bean, Jdbc.HandlerFactory.get(NamedSpringHandler.class));
            verify(context).getBean(qualifier);
        } finally {
            registration.destroy();
        }
        assertNull(Jdbc.HandlerFactory.get(NamedSpringHandler.class));
    }

    @Test
    public void testHandlerFactoryGetByClassReturnsConcurrentRegistrationWinner() {
        final SpringRaceHandler winner = new SpringRaceHandler();
        final ApplicationContext applicationContext = mock(ApplicationContext.class);

        when(applicationContext.getBean(SpringRaceHandler.class)).thenAnswer(invocation -> {
            assertTrue(Jdbc.HandlerFactory.register(winner));
            throw new IllegalStateException("simulated Spring lookup failure after concurrent registration");
        });

        new SpringApplicationContext().setApplicationContext(applicationContext);

        try {
            assertSame(winner, Jdbc.HandlerFactory.get(SpringRaceHandler.class));
        } finally {
            Jdbc.HandlerFactory.unregister(SpringRaceHandler.class);
            new SpringApplicationContext().setApplicationContext(null);
        }
    }

    @Test
    public void testHandlerFactoryIgnoresOptionalSpringLinkageFailures() {
        final String qualifier = getClass().getName() + ".linkageFailure." + System.nanoTime();
        final ApplicationContext applicationContext = mock(ApplicationContext.class);

        when(applicationContext.getBean(qualifier)).thenThrow(new NoSuchMethodError("incompatible Spring API"));
        when(applicationContext.getBean(SpringLinkageFailureHandler.class)).thenThrow(new NoClassDefFoundError("missing optional Spring type"));
        when(applicationContext.getBean(SpringLinkageFailureHandler.class.getCanonicalName())).thenThrow(new NoSuchMethodError("incompatible Spring API"));

        new SpringApplicationContext().setApplicationContext(applicationContext);

        try {
            assertNull(Jdbc.HandlerFactory.get(qualifier));
            assertNull(Jdbc.HandlerFactory.get(SpringLinkageFailureHandler.class));
        } finally {
            new SpringApplicationContext().setApplicationContext(null);
        }
    }

    /** getOrCreate then returns an instance without injected dependencies. Only the log can tell that there was a bean. */
    @ParameterizedTest
    @CsvSource({ "brokenByType, 1", "brokenByName, 1", "ambiguous, 1", "ambiguousButNamed, 0", "missing, 0" })
    void aSpringBeanThatCannotBeSuppliedIsReportedOnce(final String kind, final int warnings) {
        final String qualifier = UnavailableHandler.class.getCanonicalName();
        final java.util.function.Supplier<UnavailableHandler> broken = () -> {
            throw new IllegalStateException("cannot create the bean");
        };
        final AtomicInteger logged = new AtomicInteger();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(SpringApplicationContext.class);
            if (kind.startsWith("broken")) {
                // The type of a bean registered by name only is unknown to the lookup by type.
                final boolean named = "brokenByName".equals(kind);
                context.registerBean(named ? qualifier : "broken", named ? (Class) Object.class : UnavailableHandler.class, (java.util.function.Supplier) broken,
                        definition -> definition.setLazyInit(true));
            } else if (kind.startsWith("ambiguous")) {
                context.registerBean("one", UnavailableHandler.class, UnavailableHandler::new);
                context.registerBean("ambiguous".equals(kind) ? "two" : qualifier, UnavailableHandler.class, UnavailableHandler::new);
            }
            context.refresh();

            FailingLogAppender.withAppender(JdbcUtil.class, "Failed to look up handler " + qualifier, logged, () -> {
            }, () -> {
                final Handler<?> handler = HandlerFactory.getOrCreate(UnavailableHandler.class);
                if ("ambiguousButNamed".equals(kind)) {
                    assertSame(context.getBean(qualifier), handler);
                }
                assertSame(handler, HandlerFactory.getOrCreate(UnavailableHandler.class));
            });
        } finally {
            HandlerFactory.unregister(qualifier);
        }
        assertEquals(warnings, logged.get());
    }

    @Test
    void beanOfAnotherTypeUnderTheClassNameIsIgnored() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(SpringApplicationContext.class);
            context.registerBean(AbstractHandler.class.getCanonicalName(), String.class, () -> "not a handler");
            context.refresh();

            assertNull(Jdbc.HandlerFactory.get(AbstractHandler.class));
        }
    }

    @Test
    void registrationDuringAFailedClassLookupAvoidsTheNamedBean() {
        final String qualifier = RegisteredDuringLookupHandler.class.getCanonicalName();
        final RegisteredDuringLookupHandler registered = new RegisteredDuringLookupHandler();
        final AtomicBoolean namedBeanCreated = new AtomicBoolean();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(SpringApplicationContext.class);
            context.registerBean("failingHandler", RegisteredDuringLookupHandler.class, () -> {
                assertTrue(Jdbc.HandlerFactory.register(registered));
                throw new IllegalStateException("cannot create the bean");
            }, definition -> {
                definition.setLazyInit(true);
                definition.setPrimary(true);
            });
            context.registerBean(qualifier, RegisteredDuringLookupHandler.class, () -> {
                namedBeanCreated.set(true);
                return new RegisteredDuringLookupHandler();
            }, definition -> definition.setLazyInit(true));
            context.refresh();

            assertSame(registered, Jdbc.HandlerFactory.get(RegisteredDuringLookupHandler.class));
            assertFalse(namedBeanCreated.get());
        } finally {
            Jdbc.HandlerFactory.unregister(qualifier);
        }
    }

    @Test
    void getClassSkipsPrototypeQualifierSpringLookupAfterConcurrentRegistration() {
        final String qualifier = ShortCircuitHandler.class.getCanonicalName();
        final ShortCircuitHandler registered = new ShortCircuitHandler();
        final AtomicInteger namedFactoryCalls = new AtomicInteger();

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(SpringApplicationContext.class);
            context.registerBean(ShortCircuitHandler.class, () -> {
                assertTrue(HandlerFactory.register(registered));
                throw new IllegalStateException("typed lookup failed after registration");
            }, definition -> {
                definition.setScope(ConfigurableBeanFactory.SCOPE_PROTOTYPE);
                definition.setPrimary(true);
            });
            context.registerBean(qualifier, ShortCircuitHandler.class, () -> {
                namedFactoryCalls.incrementAndGet();
                return new ShortCircuitHandler();
            }, definition -> definition.setScope(ConfigurableBeanFactory.SCOPE_PROTOTYPE));
            context.refresh();

            assertSame(registered, HandlerFactory.get(ShortCircuitHandler.class));
            assertEquals(0, namedFactoryCalls.get());
        } finally {
            HandlerFactory.unregister(qualifier);
        }
    }

    @Test
    void namedLookupReleasesClosedContextAndUsesItsReplacement() {
        final String qualifier = getClass().getName() + ".named";
        final NamedHandler firstHandler = new NamedHandler();
        try (AnnotationConfigApplicationContext first = context(qualifier, NamedHandler.class, firstHandler)) {
            assertSame(firstHandler, Jdbc.HandlerFactory.get(qualifier));
            first.close();
            assertNull(Jdbc.HandlerFactory.get(qualifier));

            final NamedHandler replacementHandler = new NamedHandler();
            try (AnnotationConfigApplicationContext replacement = context(qualifier, NamedHandler.class, replacementHandler)) {
                assertSame(replacementHandler, Jdbc.HandlerFactory.get(qualifier));
            }
            assertNull(Jdbc.HandlerFactory.get(qualifier));
        }
    }

    @Test
    void classLookupTracksReplacementWithoutRetainingTheOldBean() {
        final String qualifier = ClassHandler.class.getCanonicalName();
        final ClassHandler firstHandler = new ClassHandler();
        try (AnnotationConfigApplicationContext first = context(qualifier, ClassHandler.class, firstHandler)) {
            assertSame(firstHandler, Jdbc.HandlerFactory.get(ClassHandler.class));
            final ClassHandler replacementHandler = new ClassHandler();
            try (AnnotationConfigApplicationContext replacement = context(qualifier, ClassHandler.class, replacementHandler)) {
                assertSame(replacementHandler, Jdbc.HandlerFactory.get(ClassHandler.class));
                first.close();
                assertSame(replacementHandler, Jdbc.HandlerFactory.get(ClassHandler.class));
            }
            assertNull(Jdbc.HandlerFactory.get(ClassHandler.class));
        }
    }

    @Test
    void lookupsRespectSpringPrototypeScope() {
        final String qualifier = PrototypeHandler.class.getCanonicalName();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(SpringApplicationContext.class);
            context.registerBean(qualifier, PrototypeHandler.class, PrototypeHandler::new,
                    definition -> definition.setScope(ConfigurableBeanFactory.SCOPE_PROTOTYPE));
            context.refresh();
            assertNotSame(Jdbc.HandlerFactory.get(qualifier), Jdbc.HandlerFactory.get(qualifier));
            assertNotSame(Jdbc.HandlerFactory.get(PrototypeHandler.class), Jdbc.HandlerFactory.get(PrototypeHandler.class));
            assertNotSame(Jdbc.HandlerFactory.getOrCreate(PrototypeHandler.class), Jdbc.HandlerFactory.getOrCreate(PrototypeHandler.class));
        }
    }

    @Test
    void daoResolvesSpringHandlersOnTheCreatingThread() {
        final AtomicReference<Thread> lookupThread = new AtomicReference<>();
        final JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:scopedHandler");

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(SpringApplicationContext.class);
            context.registerBean("callerScopedHandler", PrototypeHandler.class, () -> {
                lookupThread.set(Thread.currentThread());
                return new PrototypeHandler();
            }, definition -> definition.setScope(ConfigurableBeanFactory.SCOPE_PROTOTYPE));
            context.refresh();

            final ScopedDao dao = JdbcUtil.createDao(ScopedDao.class, dataSource);
            assertSame(Thread.currentThread(), lookupThread.get());
            assertEquals("ok", dao.probe());
        }
    }

    @Test
    void explicitRegistrationSurvivesSpringContextShutdown() {
        final String qualifier = getClass().getName() + ".registered";
        final RegisteredHandler registered = new RegisteredHandler();
        try {
            assertTrue(Jdbc.HandlerFactory.register(qualifier, registered));
            try (AnnotationConfigApplicationContext context = context(qualifier, RegisteredHandler.class, new RegisteredHandler())) {
                assertSame(registered, Jdbc.HandlerFactory.get(qualifier));
                context.close();
                assertSame(registered, Jdbc.HandlerFactory.get(qualifier));
            }
        } finally {
            Jdbc.HandlerFactory.unregister(qualifier);
        }
    }

    @Test
    void explicitRegistrationDuringSuccessfulSpringLookupTakesPrecedence() {
        final RacingHandler registered = new RacingHandler();
        try {
            try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
                context.registerBean(SpringApplicationContext.class);
                context.registerBean(RacingHandler.class, () -> {
                    assertTrue(Jdbc.HandlerFactory.register(registered));
                    return new RacingHandler();
                }, definition -> definition.setScope(ConfigurableBeanFactory.SCOPE_PROTOTYPE));
                context.refresh();

                assertSame(registered, Jdbc.HandlerFactory.get(RacingHandler.class));
                context.close();
                assertSame(registered, Jdbc.HandlerFactory.get(RacingHandler.class));
            }
        } finally {
            Jdbc.HandlerFactory.unregister(RacingHandler.class);
        }
    }

    @Test
    void explicitRegistrationDuringNamedSpringLookupTakesPrecedence() {
        final String qualifier = getClass().getName() + ".racingNamed";
        final RacingHandler registered = new RacingHandler();
        try {
            try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
                context.registerBean(SpringApplicationContext.class);
                context.registerBean(qualifier, RacingHandler.class, () -> {
                    assertTrue(Jdbc.HandlerFactory.register(qualifier, registered));
                    return new RacingHandler();
                }, definition -> definition.setScope(ConfigurableBeanFactory.SCOPE_PROTOTYPE));
                context.refresh();

                assertSame(registered, Jdbc.HandlerFactory.get(qualifier));
                context.close();
                assertSame(registered, Jdbc.HandlerFactory.get(qualifier));
            }
        } finally {
            Jdbc.HandlerFactory.unregister(qualifier);
        }
    }

    @Test
    void namedSpringBeanThatIsNotAHandlerIsIgnored() {
        final String qualifier = getClass().getName() + ".notAHandler";
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(SpringApplicationContext.class);
            context.registerBean(qualifier, String.class, () -> "not a handler");
            context.refresh();

            assertNull(Jdbc.HandlerFactory.get(qualifier));
            assertSame("not a handler", context.getBean(qualifier));
        }
    }

    @Test
    void propagatedChildCloseDoesNotClearItsParentsContext() {
        final String qualifier = getClass().getName() + ".parent";
        final NamedHandler parentHandler = new NamedHandler();
        try (AnnotationConfigApplicationContext parent = context(qualifier, NamedHandler.class, parentHandler)) {
            try (AnnotationConfigApplicationContext child = new AnnotationConfigApplicationContext()) {
                child.setParent(parent);
                child.refresh();
                assertSame(parentHandler, Jdbc.HandlerFactory.get(qualifier));
            }
            assertSame(parentHandler, Jdbc.HandlerFactory.get(qualifier));
        }
        assertNull(Jdbc.HandlerFactory.get(qualifier));
    }

    @Test
    void closingAChildWithItsOwnBridgeKeepsItsRunningParentsContext() {
        final String qualifier = getClass().getName() + ".parentWithChildBridge";
        final String childQualifier = getClass().getName() + ".childWithOwnBridge";
        final NamedHandler parentHandler = new NamedHandler();
        final NamedHandler childHandler = new NamedHandler();
        try (AnnotationConfigApplicationContext parent = context(qualifier, NamedHandler.class, parentHandler)) {
            try (AnnotationConfigApplicationContext child = new AnnotationConfigApplicationContext()) {
                child.setParent(parent);
                child.registerBean(SpringApplicationContext.class);
                child.registerBean(childQualifier, NamedHandler.class, () -> childHandler);
                child.refresh();
                assertSame(childHandler, Jdbc.HandlerFactory.get(childQualifier));
                assertSame(parentHandler, Jdbc.HandlerFactory.get(qualifier));
            }
            assertSame(parentHandler, Jdbc.HandlerFactory.get(qualifier));
            assertNull(Jdbc.HandlerFactory.get(childQualifier));
        }
        assertNull(Jdbc.HandlerFactory.get(qualifier));
    }

    // Child JVM compatibility test without Spring on the classpath

    @Tag("integration")
    @Tag("2025")
    @Test
    void registryAndCreationRemainAvailableWithoutSpringOnTheClasspath() throws Exception {
        // HandlerFactory initializes its optional Spring bridge once, so exercise absence in a fresh JVM.
        final String classpath = Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator)))
                .filter(entry -> !Path.of(entry).getFileName().toString().matches("spring-[^/]+\\.jar"))
                .collect(Collectors.joining(File.pathSeparator));
        final String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        final List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", executable).toString());
        command.addAll(List.of("-Xms16m", "-Xmx256m", "-XX:+UseSerialGC", "-XX:ActiveProcessorCount=2"));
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
        command.addAll(List.of("-cp", classpath, Probe.class.getName()));
        final Path output = tempDir.resolve("no-spring.log");
        final Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(process.waitFor(120, TimeUnit.SECONDS), "Handler compatibility probe did not finish");
            final String details = Files.readString(output);
            assertEquals(0, process.exitValue(), details);
            assertTrue(details.contains("HANDLER COMPATIBILITY PASSED"), details);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static <T extends Jdbc.Handler<?>> AnnotationConfigApplicationContext context(final String qualifier, final Class<T> type, final T handler) {
        final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(SpringApplicationContext.class);
        context.registerBean(qualifier, type, () -> handler);
        context.refresh();
        return context;
    }

    public static final class Probe {
        public static void main(final String[] args) {
            assertThrows(ClassNotFoundException.class, () -> Class.forName("org.springframework.context.ApplicationContext"));
            final String qualifier = "no-spring-handler";
            assertNull(Jdbc.HandlerFactory.get(qualifier));
            assertNull(Jdbc.HandlerFactory.get(RegisteredHandler.class));

            final RegisteredHandler registered = new RegisteredHandler();
            assertTrue(Jdbc.HandlerFactory.register(qualifier, registered));
            assertSame(registered, Jdbc.HandlerFactory.get(qualifier));
            assertFalse(Jdbc.HandlerFactory.register(qualifier, new RegisteredHandler()));
            assertNull(Jdbc.HandlerFactory.get(RegisteredHandler.class));

            assertTrue(Jdbc.HandlerFactory.register(registered));
            assertSame(registered, Jdbc.HandlerFactory.get(RegisteredHandler.class));
            assertSame(registered, Jdbc.HandlerFactory.get(RegisteredHandler.class.getCanonicalName()));

            assertNull(Jdbc.HandlerFactory.get(CreatedHandler.class));
            final Jdbc.Handler<?> created = Jdbc.HandlerFactory.getOrCreate(CreatedHandler.class);
            assertTrue(created instanceof CreatedHandler);
            assertSame(created, Jdbc.HandlerFactory.getOrCreate(CreatedHandler.class));
            assertSame(created, Jdbc.HandlerFactory.get(CreatedHandler.class));
            assertSame(created, Jdbc.HandlerFactory.get(CreatedHandler.class.getCanonicalName()));
            System.out.println("HANDLER COMPATIBILITY PASSED");
        }

        public static final class RegisteredHandler implements Jdbc.Handler<Object> {
        }

        public static final class CreatedHandler implements Jdbc.Handler<Object> {
        }
    }

    public record Item(long id) {
    }

    interface ScopedDao extends ReadOnlyDao<Item, ScopedDao> {
        @com.landawn.abacus.jdbc.annotation.Handler(qualifier = "callerScopedHandler")
        default String probe() {
            return "ok";
        }
    }

    interface SampleDao {
    }

    interface AbstractHandler extends Jdbc.Handler<Object> {
    }

    public record ExplicitHandler(int id) implements Jdbc.Handler<Object> {
    }

    public static final class UnavailableHandler implements Jdbc.Handler<Object> {
    }

    public static final class ContendedHandler implements Jdbc.Handler<Object> {
    }

    public static final class UnregisterableHandler implements Handler<Object> {
    }

    public static final class SpringInterruptedByClassHandler implements Handler<Object> {
    }

    public static final class SpringInterruptedByQualifierHandler implements Handler<Object> {
    }

    public static final class ShortCircuitHandler implements Handler<Object> {
    }

    static final class RegisteredDuringLookupHandler implements Jdbc.Handler<Object> {
    }

    public static final class FailingConstructorHandler implements Jdbc.Handler<Object> {
        static final IllegalStateException FAILURE = new IllegalStateException("handler construction failed");

        public FailingConstructorHandler() {
            throw FAILURE;
        }
    }

    public static final class NamedSpringHandler implements Jdbc.Handler<Object> {
    }

    public static final class RegisteringHandler implements Jdbc.Handler<Object> {
        static final RegisteringHandler WINNER = new RegisteringHandler(false);

        public RegisteringHandler() {
            this(true);
        }

        private RegisteringHandler(final boolean registerWinner) {
            if (registerWinner) {
                Jdbc.HandlerFactory.register(WINNER);
            }
        }
    }

    public static final class SpringRaceHandler implements Jdbc.Handler<Object> {
    }

    public static final class SpringLinkageFailureHandler implements Jdbc.Handler<Object> {
    }

    static final class RegisterByClassHandler implements Jdbc.Handler<Object> {
    }

    static final class GetOrCreateHandler implements Jdbc.Handler<Object> {
    }

    static final class TestHandler implements Jdbc.Handler<Object> {
    }

    public static final class NamedHandler implements Jdbc.Handler<Object> {
    }

    public static final class ClassHandler implements Jdbc.Handler<Object> {
    }

    public static final class PrototypeHandler implements Jdbc.Handler<Object> {
    }

    public static final class RegisteredHandler implements Jdbc.Handler<Object> {
    }

    public static final class RacingHandler implements Jdbc.Handler<Object> {
    }
}
