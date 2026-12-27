package com.jmj.trade.monitoring;

import java.util.Objects;

/**
 * A failed call to the analysis-service evaluator, carrying a short, secret-free classification code
 * (e.g. {@code HTTP_422}, {@code HTTP_5XX}, {@code TIMEOUT}, {@code UNAVAILABLE}) for the EVALUATOR
 * health source. Never carries the raw response body or exception message.
 */
class MonitoringEvaluationException extends RuntimeException {

    private final String code;

    MonitoringEvaluationException(String code, Throwable cause) {
        super(code, cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    String code() {
        return code;
    }
}
