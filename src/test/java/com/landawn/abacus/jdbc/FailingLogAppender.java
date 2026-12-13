package com.landawn.abacus.jdbc;

import java.util.concurrent.atomic.AtomicInteger;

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
        final String loggerName = loggerClass.getName();
        final Thread testThread = Thread.currentThread();
        final AbstractAppender appender = new AbstractAppender("failing-test-appender", null, PatternLayout.createDefaultLayout(), false,
                Property.EMPTY_ARRAY) {
            @Override
            public void append(final LogEvent event) {
                if (Thread.currentThread() == testThread && event.getMessage().getFormattedMessage().contains(failingMessage)) {
                    failures.incrementAndGet();
                    throw new IllegalStateException("logger failure: " + failingMessage);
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
