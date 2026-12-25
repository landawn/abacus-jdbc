package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.parser.ParserFactory;

@Tag("2025")
class DaoKryoDiagnosticCauseCycleTest {

    // Throwable.initCause rejects only a direct self-reference. A longer loop can still be formed,
    // and a subclass can report any cause, including itself.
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

    private static Throwable cycle(final int length) {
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
    @ValueSource(ints = { 0, 2, 3 })
    void aCyclicCauseChainStillProducesADiagnostic(final int length) throws Exception {
        final var diagnostic = DaoImpl.class.getDeclaredMethod("describeKryoUnavailability");
        diagnostic.setAccessible(true);
        // Initialize DaoImpl first, so only the diagnostic itself sees the stubbed factory.
        Class.forName(DaoImpl.class.getName(), true, DaoImpl.class.getClassLoader());
        final Throwable failure = cycle(length);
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
}
