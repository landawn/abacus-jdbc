package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.support.GenericApplicationContext;

import com.landawn.abacus.TestBase;

public class SpringApplicationContextTest extends TestBase {

    private SpringApplicationContext target;
    private ApplicationContext appContext;

    @BeforeEach
    public void setUp() {
        target = new SpringApplicationContext();
        appContext = mock(ApplicationContext.class);
        target.setApplicationContext(null);
    }

    @AfterEach
    void clearApplicationContext() {
        target.setApplicationContext(null);
    }

    // ---- setApplicationContext ----

    @Test
    public void testReRegisteringContextIsIdempotentAndKeepsItsPosition() {
        try (GenericApplicationContext parent = new GenericApplicationContext();
             GenericApplicationContext child = new GenericApplicationContext()) {
            final SpringApplicationContext parentBridge = new SpringApplicationContext();
            parent.registerBean(SpringApplicationContext.class, () -> parentBridge);
            parent.registerBean("value", String.class, () -> "parent");
            parent.refresh();
            parentBridge.setApplicationContext(parent);

            child.setParent(parent);
            child.registerBean(SpringApplicationContext.class, () -> target);
            child.registerBean("value", String.class, () -> "child");
            child.refresh();
            target.setApplicationContext(child);

            // A repeated injection, or another (e.g. lazily created) bridge of an already registered context,
            // neither duplicates it nor moves it ahead of a context registered later.
            target.setApplicationContext(child);
            parentBridge.setApplicationContext(parent);
            new SpringApplicationContext().setApplicationContext(parent);
            assertSame("child", target.getBean("value"));

            child.close();
            assertSame("parent", target.getBean("value"));

            // One close removes the context however often it was registered.
            parent.close();
            assertNull(target.getBean("value"));
        } finally {
            target.setApplicationContext(null);
        }
    }

    @Test
    void movingABridgeToAnotherContextReleasesItsOldRegistration() {
        try (AnnotationConfigApplicationContext first = new AnnotationConfigApplicationContext();
             AnnotationConfigApplicationContext second = new AnnotationConfigApplicationContext()) {
            first.registerBean("value", String.class, () -> "first");
            second.registerBean("value", String.class, () -> "second");
            first.refresh();
            second.refresh();

            final SpringApplicationContext bridge = new SpringApplicationContext();
            bridge.setApplicationContext(first);
            bridge.setApplicationContext(second);
            assertEquals("second", bridge.getBean("value"));

            bridge.destroy();
            assertNull(bridge.getBean("value"));
        }
    }

    @Test
    void populateOnlyAutowiringRegistersTheContext() throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            final Object value = new Object();
            context.registerBean("value", Object.class, () -> value);
            context.refresh();
            assertNull(new SpringApplicationContext().getBean("value"));

            final SpringApplicationContext bridge = new SpringApplicationContext();
            context.getAutowireCapableBeanFactory().autowireBean(bridge);

            assertSame(value, new SpringApplicationContext().getBean("value"));
            assertEquals(List.of(context), registeredContexts());

            // Not a bean of the context: its own destroy() releases the registration.
            bridge.destroy();
            assertNull(new SpringApplicationContext().getBean("value"));
            assertEquals(List.of(), registeredContexts());
        }
    }

    @Test
    void plainBeanFactoryWithAnnotationProcessingCreatesTheBridgeWithoutAContext() throws Exception {
        final DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        final AutowiredAnnotationBeanPostProcessor processor = new AutowiredAnnotationBeanPostProcessor();
        processor.setBeanFactory(beanFactory);
        beanFactory.addBeanPostProcessor(processor);
        beanFactory.registerBeanDefinition("bridge", new RootBeanDefinition(SpringApplicationContext.class));
        beanFactory.registerSingleton("value", new Object());

        try {
            final SpringApplicationContext bridge = beanFactory.getBean("bridge", SpringApplicationContext.class);
            beanFactory.autowireBean(new SpringApplicationContext());

            assertEquals(List.of(), registeredContexts());
            assertNull(bridge.getBean("value"));
            assertNull(new SpringApplicationContext().getBean(Object.class));
        } finally {
            beanFactory.destroySingletons();
        }

        assertEquals(List.of(), registeredContexts());
    }

    @Test
    void initializationAloneRegistersTheContext() throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            final Object value = new Object();
            context.registerBean("value", Object.class, () -> value);
            context.refresh();

            final SpringApplicationContext bridge = new SpringApplicationContext();
            context.getAutowireCapableBeanFactory().initializeBean(bridge, "bridge");

            assertSame(value, new SpringApplicationContext().getBean("value"));
            assertEquals(List.of(context), registeredContexts());

            bridge.destroy();
            assertNull(new SpringApplicationContext().getBean("value"));
        }
    }

    @Test
    void fullBeanLifecycleRegistersTheContextExactlyOnceAndCloseReleasesIt() throws Exception {
        final SpringApplicationContext lookup = new SpringApplicationContext();

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            final Object value = new Object();
            context.registerBean("bridge", SpringApplicationContext.class);
            context.registerBean("value", Object.class, () -> value);
            context.refresh();

            assertSame(value, lookup.getBean("value"));
            assertEquals(List.of(context), registeredContexts());

            // Populating and initializing the same bean again (as both mechanisms did above) changes nothing.
            final SpringApplicationContext bridge = context.getBean("bridge", SpringApplicationContext.class);
            context.getAutowireCapableBeanFactory().autowireBean(bridge);
            context.getAutowireCapableBeanFactory().initializeBean(bridge, "bridge");
            assertEquals(List.of(context), registeredContexts());
        }

        assertNull(lookup.getBean("value"));
        assertEquals(List.of(), registeredContexts());
    }

    @Test
    void parentAndChildBridgesEachRegisterTheirOwnContextOnce() throws Exception {
        final SpringApplicationContext lookup = new SpringApplicationContext();

        try (AnnotationConfigApplicationContext parent = new AnnotationConfigApplicationContext()) {
            final Object parentValue = new Object();
            parent.registerBean("bridge", SpringApplicationContext.class);
            parent.registerBean("value", Object.class, () -> parentValue);
            parent.refresh();

            try (AnnotationConfigApplicationContext child = new AnnotationConfigApplicationContext()) {
                final Object childValue = new Object();
                child.setParent(parent);
                child.registerBean("bridge", SpringApplicationContext.class);
                child.registerBean("value", Object.class, () -> childValue);
                child.refresh();

                assertEquals(List.of(parent, child), registeredContexts());
                assertSame(childValue, lookup.getBean("value"));
            }

            assertEquals(List.of(parent), registeredContexts());
            assertSame(parentValue, lookup.getBean("value"));
        }

        assertNull(lookup.getBean("value"));
    }

    // ---- destroy ----

    @Test
    void destroyingOneOfTwoBridgesKeepsTheLiveContext() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean("value", String.class, () -> "shared");
            context.refresh();

            final SpringApplicationContext first = new SpringApplicationContext();
            final SpringApplicationContext second = new SpringApplicationContext();
            first.setApplicationContext(context);
            second.setApplicationContext(context);
            second.setApplicationContext(context);
            first.destroy();

            assertEquals("shared", first.getBean("value"));
            second.destroy();
            assertNull(first.getBean("value"));
        }
    }

    @Test
    void destroyCannotUnregisterANewerRegistrationOfTheSameObjectAfterReset() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean("value", String.class, () -> "new");
            context.refresh();
            final SpringApplicationContext oldBridge = new SpringApplicationContext();
            final SpringApplicationContext newBridge = new SpringApplicationContext();
            oldBridge.setApplicationContext(context);
            newBridge.setApplicationContext(null);
            newBridge.setApplicationContext(context);
            oldBridge.destroy();

            assertEquals("new", newBridge.getBean("value"));
            newBridge.destroy();
            assertNull(newBridge.getBean("value"));
        }
    }

    @Test
    void failedRefreshReleasesAnAutomaticallyInjectedContextWithoutACloseEvent() {
        final AtomicInteger closeEvents = new AtomicInteger();
        final SpringApplicationContext lookup = new SpringApplicationContext();

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.addApplicationListener(event -> {
                if (event instanceof ContextClosedEvent) {
                    closeEvents.incrementAndGet();
                }
            });
            context.registerBean("bridge", SpringApplicationContext.class);
            context.registerBean("value", Object.class, Object::new);
            context.registerBean("failure", Object.class, () -> {
                assertSame(context.getBean("value"), lookup.getBean("value"));
                throw new IllegalStateException("refresh failed after the bridge was injected");
            }, definition -> definition.setDependsOn("bridge"));

            assertThrows(BeanCreationException.class, context::refresh);
            assertEquals(0, closeEvents.get());
            assertNull(lookup.getBean("value"));
            assertNull(lookup.getBean(Object.class));
            assertNull(lookup.getBean("value", Object.class));
        }
    }

    @Test
    void failedRefreshDoesNotReleaseAContextInstalledByAnotherBridge() {
        try (AnnotationConfigApplicationContext failedContext = new AnnotationConfigApplicationContext();
             AnnotationConfigApplicationContext replacement = new AnnotationConfigApplicationContext()) {
            final Object replacementValue = new Object();
            replacement.registerBean("bridge", SpringApplicationContext.class);
            replacement.registerBean("value", Object.class, () -> replacementValue);
            failedContext.registerBean("bridge", SpringApplicationContext.class);
            failedContext.registerBean("failure", Object.class, () -> {
                replacement.refresh();
                throw new IllegalStateException("old refresh failed after its context was replaced");
            }, definition -> definition.setDependsOn("bridge"));

            assertThrows(BeanCreationException.class, failedContext::refresh);
            assertSame(replacementValue, new SpringApplicationContext().getBean("value"));
        }
    }

    @Test
    void repeatedDestructionIsHarmlessAndDoesNotReleaseALaterContext() {
        try (AnnotationConfigApplicationContext first = new AnnotationConfigApplicationContext();
             AnnotationConfigApplicationContext replacement = new AnnotationConfigApplicationContext()) {
            first.registerBean("value", Object.class, Object::new);
            first.refresh();
            final Object replacementValue = new Object();
            replacement.registerBean("value", Object.class, () -> replacementValue);
            replacement.refresh();

            final SpringApplicationContext bridge = new SpringApplicationContext();
            bridge.setApplicationContext(first);
            bridge.destroy();
            assertNull(new SpringApplicationContext().getBean("value"));
            bridge.destroy();
            assertNull(new SpringApplicationContext().getBean("value"));

            // A second destroy() after another bridge installed a live context must leave that context alone.
            new SpringApplicationContext().setApplicationContext(replacement);
            bridge.destroy();
            assertSame(replacementValue, new SpringApplicationContext().getBean("value"));
        }
    }

    // ---- onApplicationEvent(ContextClosedEvent) ----

    @Test
    public void testClosingRegisteredContextClearsSharedHolder() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean(SpringApplicationContext.class, () -> target);
            context.registerBean("value", String.class, () -> "available");
            context.refresh();
            target.setApplicationContext(context);

            assertSame("available", new SpringApplicationContext().getBean("value"));
            context.close();

            assertNull(target.getBean("value"));
            assertNull(target.getBean(String.class));
            assertNull(target.getBean("value", String.class));
        } finally {
            target.setApplicationContext(null);
        }
    }

    @Test
    public void testClosingOldContextPreservesReplacementContext() {
        try (GenericApplicationContext oldContext = new GenericApplicationContext();
             GenericApplicationContext replacementContext = new GenericApplicationContext()) {
            oldContext.registerBean(SpringApplicationContext.class, () -> target);
            oldContext.refresh();
            target.setApplicationContext(oldContext);

            final SpringApplicationContext replacementBridge = new SpringApplicationContext();
            replacementContext.registerBean(SpringApplicationContext.class, () -> replacementBridge);
            replacementContext.registerBean("value", String.class, () -> "replacement");
            replacementContext.refresh();
            replacementBridge.setApplicationContext(replacementContext);

            oldContext.close();
            assertSame("replacement", target.getBean("value"));

            replacementContext.close();
            assertNull(target.getBean("value"));
        } finally {
            target.setApplicationContext(null);
        }
    }

    @Test
    public void testClosingChildContextFallsBackToStillRunningParent() {
        try (GenericApplicationContext parent = new GenericApplicationContext();
             GenericApplicationContext child = new GenericApplicationContext()) {
            final SpringApplicationContext parentBridge = new SpringApplicationContext();
            parent.registerBean(SpringApplicationContext.class, () -> parentBridge);
            parent.registerBean("value", String.class, () -> "parent");
            parent.refresh();
            parentBridge.setApplicationContext(parent);

            child.setParent(parent);
            child.registerBean(SpringApplicationContext.class, () -> target);
            child.registerBean("childOnly", String.class, () -> "child");
            child.refresh();
            target.setApplicationContext(child);

            assertSame("child", target.getBean("childOnly"));
            assertSame("parent", target.getBean("value"));

            child.close();
            assertSame("parent", target.getBean("value"));
            assertSame("parent", new SpringApplicationContext().getBean("value", String.class));
            assertThrows(NoSuchBeanDefinitionException.class, () -> target.getBean("childOnly"));

            parent.close();
            assertNull(target.getBean("value"));
        } finally {
            target.setApplicationContext(null);
        }
    }

    @Test
    public void testReleasingOneContextKeepsTheOthersInRegistrationOrder() {
        final ApplicationContext first = mock(ApplicationContext.class);
        final ApplicationContext second = mock(ApplicationContext.class);
        final ApplicationContext third = mock(ApplicationContext.class);
        when(first.getBean("value")).thenReturn("first");
        when(second.getBean("value")).thenReturn("second");
        when(third.getBean("value")).thenReturn("third");
        final SpringApplicationContext firstBridge = new SpringApplicationContext();
        final SpringApplicationContext secondBridge = new SpringApplicationContext();
        final SpringApplicationContext thirdBridge = new SpringApplicationContext();

        try {
            firstBridge.setApplicationContext(first);
            secondBridge.setApplicationContext(second);
            thirdBridge.setApplicationContext(third);
            assertSame("third", target.getBean("value"));

            // Releasing a context other than the newest leaves the lookup context unchanged.
            target.onApplicationEvent(new ContextClosedEvent(second));
            assertSame("third", target.getBean("value"));

            // Destroying the newest context's bridge falls back to the newest one still registered.
            thirdBridge.destroy();
            assertSame("first", target.getBean("value"));

            secondBridge.destroy();
            assertSame("first", target.getBean("value"));

            firstBridge.destroy();
            assertNull(target.getBean("value"));
        } finally {
            target.setApplicationContext(null);
        }
    }

    @Test
    void bridgeImplementsApplicationContextAwareInPlainGenericContextAndClearsInjectedRefOnCloseEvent() throws Exception {
        try (GenericApplicationContext plainContext = new GenericApplicationContext()) {
            final Object value = new Object();
            plainContext.registerBean("bridge", SpringApplicationContext.class, SpringApplicationContext::new);
            plainContext.registerBean("value", Object.class, () -> value);
            plainContext.refresh();

            final SpringApplicationContext bridge = plainContext.getBean("bridge", SpringApplicationContext.class);
            assertSame(value, new SpringApplicationContext().getBean("value"));

            final Field injectedField = SpringApplicationContext.class.getDeclaredField("registration");
            injectedField.setAccessible(true);
            final Object registration = injectedField.get(bridge);
            assertSame(plainContext, registeredContext(registration));

            bridge.onApplicationEvent(new ContextClosedEvent(plainContext));
            assertNull(registeredContext(registration));
            assertNull(new SpringApplicationContext().getBean("value"));
        }
    }

    @Test
    void destroyAfterCloseEventDoesNotReleaseTheSameContextRegisteredAgainByAnotherBridge() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            final Object value = new Object();
            context.registerBean("value", Object.class, () -> value);
            context.refresh();

            final SpringApplicationContext bridge = new SpringApplicationContext();
            bridge.setApplicationContext(context);
            bridge.onApplicationEvent(new ContextClosedEvent(context));
            assertNull(new SpringApplicationContext().getBean("value"));

            new SpringApplicationContext().setApplicationContext(context);
            bridge.destroy();
            assertSame(value, new SpringApplicationContext().getBean("value"));
        }
    }

    @Test
    void closeEventOfAnotherContextKeepsTheBridgeRegistrationForItsDestroy() {
        try (AnnotationConfigApplicationContext own = new AnnotationConfigApplicationContext();
             AnnotationConfigApplicationContext other = new AnnotationConfigApplicationContext()) {
            final Object value = new Object();
            own.registerBean("value", Object.class, () -> value);
            own.refresh();
            other.refresh();

            final SpringApplicationContext bridge = new SpringApplicationContext();
            bridge.setApplicationContext(own);
            bridge.onApplicationEvent(new ContextClosedEvent(other));
            assertSame(value, new SpringApplicationContext().getBean("value"));

            bridge.destroy();
            assertNull(new SpringApplicationContext().getBean("value"));
        }
    }

    // ---- Constructor and getBean ----

    @Test
    public void testTypeAndConstructorArePublic() throws NoSuchMethodException {
        assertTrue(Modifier.isPublic(SpringApplicationContext.class.getModifiers()));
        assertTrue(Modifier.isPublic(SpringApplicationContext.class.getDeclaredConstructor().getModifiers()));
    }

    @Test
    public void testGetBean() {
        final Object bean = new Object();
        when(appContext.getBean("beanName")).thenReturn(bean);

        target.setApplicationContext(appContext);

        assertSame(bean, target.getBean("beanName"));
    }

    @Test
    public void testGetBean_NullApplicationContext() {
        assertNull(target.getBean("beanName"));
    }

    @Test
    public void testGetBean_Class() {
        when(appContext.getBean(String.class)).thenReturn("bean");

        target.setApplicationContext(appContext);

        assertSame("bean", target.getBean(String.class));
    }

    @Test
    public void testGetBean_Class_NullApplicationContext() {
        assertNull(target.getBean(String.class));
    }

    @Test
    public void testGetBean_NameAndClass() {
        when(appContext.getBean("beanName", String.class)).thenReturn("bean");

        target.setApplicationContext(appContext);

        assertSame("bean", target.getBean("beanName", String.class));
    }

    @Test
    public void testBeanCreationFailuresPropagateFromEveryLookup() {
        final BeanCreationException failure = new BeanCreationException("beanName", "creation failed");
        when(appContext.getBean("beanName")).thenThrow(failure);
        when(appContext.getBean(String.class)).thenThrow(failure);
        when(appContext.getBean("beanName", String.class)).thenThrow(failure);
        target.setApplicationContext(appContext);

        try {
            assertSame(failure, assertThrows(BeanCreationException.class, () -> target.getBean("beanName")));
            assertSame(failure, assertThrows(BeanCreationException.class, () -> target.getBean(String.class)));
            assertSame(failure, assertThrows(BeanCreationException.class, () -> target.getBean("beanName", String.class)));
        } finally {
            target.setApplicationContext(null);
        }
    }

    @Test
    public void testLookupValidationDependsOnContextAvailabilityAndState() {
        assertNull(target.getBean((String) null));
        assertNull(target.getBean((Class<?>) null));
        assertNull(target.getBean(null, String.class));

        try (GenericApplicationContext context = new GenericApplicationContext()) {
            target.setApplicationContext(context);
            assertThrows(IllegalStateException.class, () -> target.getBean((String) null));
            assertThrows(IllegalStateException.class, () -> target.getBean((Class<?>) null));
            assertThrows(IllegalStateException.class, () -> target.getBean(null, String.class));

            context.refresh();
            assertThrows(IllegalArgumentException.class, () -> target.getBean((String) null));
            assertThrows(IllegalArgumentException.class, () -> target.getBean((Class<?>) null));
            assertThrows(IllegalArgumentException.class, () -> target.getBean(null, String.class));
        } finally {
            target.setApplicationContext(null);
        }
    }

    private static ApplicationContext registeredContext(final Object registration) throws ReflectiveOperationException {
        final Field field = registration.getClass().getDeclaredField("context");
        field.setAccessible(true);
        return (ApplicationContext) field.get(registration);
    }

    private static List<ApplicationContext> registeredContexts() throws Exception {
        final Field field = SpringApplicationContext.class.getDeclaredField("registeredContexts");
        field.setAccessible(true);

        synchronized (SpringApplicationContext.class) {
            final var contexts = new ArrayList<ApplicationContext>();
            for (final Object registration : (List<?>) field.get(null)) {
                contexts.add(registeredContext(registration));
            }
            return contexts;
        }
    }
}
