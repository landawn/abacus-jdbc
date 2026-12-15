package com.landawn.abacus.jdbc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.layout.PatternLayout;

/** Installs a throwing Log4j appender for one operation, then restores the previous logger configuration. */
final class FailingLogAppender {
    private FailingLogAppender() {
    }

    static void withLoggerFailingOn(final String failingMessage, final AtomicInteger failures, final Runnable action) {
        withLoggerFailingOn(JdbcUtil.class, failingMessage, failures, action);
    }

    static void withLoggerFailingOn(final Class<?> loggerClass, final String failingMessage, final AtomicInteger failures, final Runnable action) {
        withAppender(loggerClass, failingMessage, failures, () -> {
            throw new IllegalStateException("logger failure: " + failingMessage);
        }, action);
    }

    static void withLoggerThrowingErrorOn(final Class<?> loggerClass, final String failingMessage, final AtomicInteger failures,
            final Supplier<Error> errorSupplier, final Runnable action) {
        // Log4j wraps an appender Error in a RuntimeException. Deliver it at the logSafely boundary
        // to model a logger that throws the original Error directly.
        final AtomicReference<Error> pending = new AtomicReference<>();
        withAppender(loggerClass, failingMessage, failures, () -> pending.set(errorSupplier.get()), () -> {
            try (var jdbc = mockStatic(JdbcUtil.class, CALLS_REAL_METHODS)) {
                jdbc.when(() -> JdbcUtil.logSafely(any(Runnable.class))).thenAnswer(inv -> {
                    inv.callRealMethod();
                    final Error error = pending.getAndSet(null);
                    if (error != null) {
                        throw error;
                    }
                    return null;
                });
                action.run();
            }
        });
    }

    static void withAppender(final Class<?> loggerClass, final String failingMessage, final AtomicInteger failures, final Runnable onMatch,
            final Runnable action) {
        final String loggerName = loggerClass.getName();
        final Thread testThread = Thread.currentThread();
        final AbstractAppender appender = new AbstractAppender("failing-test-appender", null, PatternLayout.createDefaultLayout(), false,
                Property.EMPTY_ARRAY) {
            @Override
            public void append(final LogEvent event) {
                if (Thread.currentThread() == testThread && event.getMessage().getFormattedMessage().contains(failingMessage)) {
                    failures.incrementAndGet();
                    onMatch.run();
                }
            }
        };
        final LoggerContext context = (LoggerContext) LogManager.getContext(false);
        final var config = context.getConfiguration();
        final LoggerConfig previous = config.getLoggers().get(loggerName);
        final LoggerConfig logger = new LoggerConfig(loggerName, Level.DEBUG, false);
        appender.start();
        logger.addAppender(appender, Level.DEBUG, null);

        // WHY removed first: Configuration.addLogger keeps an existing LoggerConfig of that name (putIfAbsent), such as
        // one an earlier test class left behind by setting this logger's level; the failing appender was then never
        // installed and the test passed or failed depending on the order of the test classes.
        if (previous != null) {
            config.removeLogger(loggerName);
        }

        config.addLogger(loggerName, logger);
        context.updateLoggers();

        try {
            action.run();
        } finally {
            config.removeLogger(loggerName);

            if (previous != null) {
                config.addLogger(loggerName, previous);
            }

            context.updateLoggers();
            appender.stop();
        }
    }
}
