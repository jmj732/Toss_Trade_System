package com.jmj.trade.scheduling;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class SchedulingErrorHandlerTest {

    @Test
    void swallowsTheErrorSoTheRepeatingTaskStaysScheduled() {
        var handler = new SchedulingErrorHandler("monitoring");

        assertThatCode(() -> handler.handleError(new IllegalStateException("boom")))
                .doesNotThrowAnyException();
    }

    @Test
    void logsAWarningWithThePoolContext() {
        var logger = (Logger) LoggerFactory.getLogger(SchedulingErrorHandler.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            new SchedulingErrorHandler("order-outbox").handleError(new RuntimeException("x"));

            assertThat(logs.list)
                    .anySatisfy(event -> {
                        assertThat(event.getLevel()).isEqualTo(Level.WARN);
                        assertThat(event.getKeyValuePairs())
                                .anySatisfy(pair -> {
                                    assertThat(pair.key).isEqualTo("pool");
                                    assertThat(pair.value).isEqualTo("order-outbox");
                                });
                    });
        } finally {
            logger.detachAppender(logs);
        }
    }
}
