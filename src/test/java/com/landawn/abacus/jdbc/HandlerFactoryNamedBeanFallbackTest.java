package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.landawn.abacus.TestBase;

/** {@code HandlerFactory.get(Class)} looks for a Spring bean named like the class when the lookup by type finds none or several. */
class HandlerFactoryNamedBeanFallbackTest extends TestBase {

    static final class RegisteredDuringLookupHandler implements Jdbc.Handler<Object> {
    }

    interface AbstractHandler extends Jdbc.Handler<Object> {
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
}
