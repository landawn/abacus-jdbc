package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.event.ContextClosedEvent;

@Tag("2025")
class SpringApplicationContextLifecycleTest {
    @AfterEach
    void resetSharedContext() {
        new SpringApplicationContext().setApplicationContext(null);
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

    @Test
    void bridgeImplementsApplicationContextAwareInPlainGenericContextAndClearsInjectedRefOnCloseEvent() throws Exception {
        try (org.springframework.context.support.GenericApplicationContext plainContext = new org.springframework.context.support.GenericApplicationContext()) {
            final Object value = new Object();
            plainContext.registerBean("bridge", SpringApplicationContext.class, SpringApplicationContext::new);
            plainContext.registerBean("value", Object.class, () -> value);
            plainContext.refresh();

            final SpringApplicationContext bridge = plainContext.getBean("bridge", SpringApplicationContext.class);
            assertSame(value, new SpringApplicationContext().getBean("value"));

            final java.lang.reflect.Field injectedField = SpringApplicationContext.class.getDeclaredField("registration");
            injectedField.setAccessible(true);
            final Object registration = injectedField.get(bridge);
            assertSame(plainContext, registeredContext(registration));

            bridge.onApplicationEvent(new ContextClosedEvent(plainContext));
            assertNull(registeredContext(registration));
            assertNull(new SpringApplicationContext().getBean("value"));
        }
    }

    // The close event releases the bridge's ownership of the closed context: a destroy() after the same context instance
    // was registered again by another bridge must not remove that newer registration.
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

    // A close event of another context (for example a child context's event delivered to the parent's listeners) keeps the
    // bridge's own registration, which its destroy() still releases.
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

    private static ApplicationContext registeredContext(final Object registration) throws ReflectiveOperationException {
        final java.lang.reflect.Field field = registration.getClass().getDeclaredField("context");
        field.setAccessible(true);
        return (ApplicationContext) field.get(registration);
    }

    private static java.util.List<ApplicationContext> registeredContexts() throws Exception {
        final java.lang.reflect.Field field = SpringApplicationContext.class.getDeclaredField("registeredContexts");
        field.setAccessible(true);

        synchronized (SpringApplicationContext.class) {
            final var contexts = new java.util.ArrayList<ApplicationContext>();
            for (final Object registration : (java.util.List<?>) field.get(null)) {
                contexts.add(registeredContext(registration));
            }
            return contexts;
        }
    }

    // BUG FIX: the setter was @Autowired in 4.10.0. As an ApplicationContextAware callback only, it was not called for an
    // instance Spring merely populates (autowireBean, @Configurable, SpringBeanAutowiringSupport): Spring runs the Aware
    // callbacks only when it initializes a bean, so such a bridge registered no context and every lookup returned null.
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
            assertEquals(java.util.List.of(context), registeredContexts());

            // Not a bean of the context: its own destroy() releases the registration.
            bridge.destroy();
            assertNull(new SpringApplicationContext().getBean("value"));
            assertEquals(java.util.List.of(), registeredContexts());
        }
    }

    // BUG FIX: the setter was a required @Autowired injection point. A bean factory with annotation processing that is no
    // ApplicationContext has no context to inject, so creating a bridge bean, or autowiring an existing bridge, failed with
    // "No qualifying bean of type ApplicationContext" (also in 4.10.0). The optional setter is skipped there: the bridge is
    // created, registers nothing, and its lookups return null, as before a context is supplied.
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

            assertEquals(java.util.List.of(), registeredContexts());
            assertNull(bridge.getBean("value"));
            assertNull(new SpringApplicationContext().getBean(Object.class));
        } finally {
            beanFactory.destroySingletons();
        }

        assertEquals(java.util.List.of(), registeredContexts());
    }

    // The Aware callback alone (no annotation-driven injection of this instance) still registers the context.
    @Test
    void initializationAloneRegistersTheContext() throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            final Object value = new Object();
            context.registerBean("value", Object.class, () -> value);
            context.refresh();

            final SpringApplicationContext bridge = new SpringApplicationContext();
            context.getAutowireCapableBeanFactory().initializeBean(bridge, "bridge");

            assertSame(value, new SpringApplicationContext().getBean("value"));
            assertEquals(java.util.List.of(context), registeredContexts());

            bridge.destroy();
            assertNull(new SpringApplicationContext().getBean("value"));
        }
    }

    // A bean of an annotation-driven context is supplied its context twice (the @Autowired setter, then the Aware callback):
    // it is registered once, and closing the context still clears the holder.
    @Test
    void fullBeanLifecycleRegistersTheContextExactlyOnceAndCloseReleasesIt() throws Exception {
        final SpringApplicationContext lookup = new SpringApplicationContext();

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            final Object value = new Object();
            context.registerBean("bridge", SpringApplicationContext.class);
            context.registerBean("value", Object.class, () -> value);
            context.refresh();

            assertSame(value, lookup.getBean("value"));
            assertEquals(java.util.List.of(context), registeredContexts());

            // Populating and initializing the same bean again (as both mechanisms did above) changes nothing.
            final SpringApplicationContext bridge = context.getBean("bridge", SpringApplicationContext.class);
            context.getAutowireCapableBeanFactory().autowireBean(bridge);
            context.getAutowireCapableBeanFactory().initializeBean(bridge, "bridge");
            assertEquals(java.util.List.of(context), registeredContexts());
        }

        assertNull(lookup.getBean("value"));
        assertEquals(java.util.List.of(), registeredContexts());
    }

    // With a parent and a child context that each define a bridge, each bridge is supplied its own context by both
    // mechanisms; closing the child falls back to the parent.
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

                assertEquals(java.util.List.of(parent, child), registeredContexts());
                assertSame(childValue, lookup.getBean("value"));
            }

            assertEquals(java.util.List.of(parent), registeredContexts());
            assertSame(parentValue, lookup.getBean("value"));
        }

        assertNull(lookup.getBean("value"));
    }
}
