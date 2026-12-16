package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

@Tag("2025")
class HandlerFactoryAtomicRegistrationTest {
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

    public record ExplicitHandler(int id) implements Jdbc.Handler<Object> {
    }

    @Test
    void returnsTheWinnerEvenIfItIsUnregisteredBeforeASecondLookup() {
        final ContendedHandler winner = new ContendedHandler();
        try (MockedStatic<Jdbc.HandlerFactory> registry = mockStatic(Jdbc.HandlerFactory.class, CALLS_REAL_METHODS)) {
            // Reproduce the race without depending on thread scheduling. Another caller registers
            // after the initial miss, then unregisters before any fallback lookup can observe it.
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

    public static final class ContendedHandler implements Jdbc.Handler<Object> {
    }
}
